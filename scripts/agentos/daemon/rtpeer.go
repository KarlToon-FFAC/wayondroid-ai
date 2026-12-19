package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"sync"
	"time"

	"github.com/pion/transport/v5"
	"github.com/pion/transport/v5/stdnet"
	"github.com/pion/webrtc/v4"
	"github.com/pion/webrtc/v4/pkg/media"
)

const (
	pcmuClockRate        = 8000
	audioFrameDuration   = 20 * time.Millisecond
	inputSamplesPerFrame = 320 // 16 kHz, mono, 20 ms
	inputBytesPerFrame   = inputSamplesPerFrame * 2
	pcmuSamplesPerFrame  = 160 // 8 kHz, mono, 20 ms
)

// newRTPeer creates a peer which accepts 16 kHz signed PCM from input and
// writes received PCMU audio as 24 kHz signed PCM to output. Only PCMU is
// offered. Data-channel callbacks receive only the type and transient item ID.
func newRTPeer(
	ctx context.Context,
	input io.Reader,
	output io.Writer,
	onReady func(),
	onFailure func(error),
	onEvent func(string, string),
	accepted <-chan struct{},
) (offer string, answer func(string) error, closePeer func(), err error) {
	if ctx == nil {
		return "", nil, nil, errors.New("nil context")
	}
	if input == nil {
		return "", nil, nil, errors.New("nil audio input")
	}
	if output == nil {
		return "", nil, nil, errors.New("nil audio output")
	}

	mediaEngine := &webrtc.MediaEngine{}
	if err := mediaEngine.RegisterCodec(webrtc.RTPCodecParameters{
		RTPCodecCapability: webrtc.RTPCodecCapability{
			MimeType:  webrtc.MimeTypePCMU,
			ClockRate: pcmuClockRate,
			Channels:  1,
		},
		PayloadType: 0, // PCMU's static RTP payload type
	}, webrtc.RTPCodecTypeAudio); err != nil {
		return "", nil, nil, err
	}
	routeNet, err := newRTPeerNet()
	if err != nil {
		return "", nil, nil, err
	}
	settings := webrtc.SettingEngine{}
	// VPNs can drop UDP media. Also negotiate active ICE-TCP on the server's port 443.
	settings.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4, webrtc.NetworkTypeTCP4})
	settings.SetNet(routeNet)
	api := webrtc.NewAPI(webrtc.WithMediaEngine(mediaEngine), webrtc.WithSettingEngine(settings))
	pc, err := api.NewPeerConnection(webrtc.Configuration{})
	if err != nil {
		return "", nil, nil, err
	}

	lifecycleCtx, cancel := context.WithCancel(ctx)
	var closeOnce sync.Once
	closePeer = func() {
		closeOnce.Do(func() {
			cancel()
			if closer, ok := input.(io.Closer); ok {
				_ = closer.Close()
			}
			_ = pc.Close()
		})
	}
	// Close sockets and stop the audio loops if the caller cancels its context.
	go func() {
		<-lifecycleCtx.Done()
		closePeer()
	}()

	mediaReady := make(chan struct{})
	var mediaOnce sync.Once
	pc.OnICEConnectionStateChange(func(state webrtc.ICEConnectionState) {
		realtimeICEEvent(lifecycleCtx, state, onFailure)
	})
	pc.OnConnectionStateChange(func(state webrtc.PeerConnectionState) {
		switch state {
		case webrtc.PeerConnectionStateConnected:
			mediaOnce.Do(func() { close(mediaReady) })
		case webrtc.PeerConnectionStateFailed:
			if lifecycleCtx.Err() == nil {
				onFailure(rtNetworkFailed)
			}
		}
	})

	codec := webrtc.RTPCodecCapability{
		MimeType:  webrtc.MimeTypePCMU,
		ClockRate: pcmuClockRate,
		Channels:  1,
	}
	localTrack, err := webrtc.NewTrackLocalStaticSample(codec, "audio", "agentos")
	if err != nil {
		closePeer()
		return "", nil, closePeer, err
	}
	sender, err := pc.AddTrack(localTrack)
	if err != nil {
		closePeer()
		return "", nil, closePeer, err
	}
	// Drain RTCP so Pion's sender can process feedback and release buffers.
	go func() {
		buf := make([]byte, 1500)
		for {
			if _, _, readErr := sender.Read(buf); readErr != nil {
				return
			}
		}
	}()

	dataChannel, err := pc.CreateDataChannel("oai-events", nil)
	if err != nil {
		closePeer()
		return "", nil, closePeer, err
	}
	dataChannel.OnMessage(func(message webrtc.DataChannelMessage) {
		var event struct {
			Type   string `json:"type"`
			ItemID string `json:"item_id"`
		}
		if onEvent != nil && json.Unmarshal(message.Data, &event) == nil {
			onEvent(event.Type, event.ItemID)
		}
	})

	pc.OnTrack(func(remoteTrack *webrtc.TrackRemote, _ *webrtc.RTPReceiver) {
		if remoteTrack.Codec().MimeType != webrtc.MimeTypePCMU || remoteTrack.Codec().ClockRate != pcmuClockRate {
			onFailure(rtMediaCodec)
			return
		}
		go receivePCMU(lifecycleCtx, remoteTrack, output, onFailure)
	})

	localOffer, err := pc.CreateOffer(nil)
	if err != nil {
		closePeer()
		return "", nil, closePeer, err
	}
	gatheringComplete := webrtc.GatheringCompletePromise(pc)
	if err = pc.SetLocalDescription(localOffer); err != nil {
		closePeer()
		return "", nil, closePeer, err
	}
	select {
	case <-gatheringComplete:
	case <-lifecycleCtx.Done():
		closePeer()
		return "", nil, closePeer, lifecycleCtx.Err()
	}
	if pc.LocalDescription() == nil {
		closePeer()
		return "", nil, closePeer, errors.New("local SDP was not generated")
	}
	offer = pc.LocalDescription().SDP

	var answerMu sync.Mutex
	answerSet := false
	answer = func(sdp string) error {
		answerMu.Lock()
		defer answerMu.Unlock()
		if answerSet {
			return errors.New("remote SDP answer already set")
		}
		if lifecycleCtx.Err() != nil {
			return lifecycleCtx.Err()
		}
		if sdp == "" {
			return errors.New("empty SDP answer")
		}
		if setErr := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: sdp}); setErr != nil {
			return setErr
		}
		answerSet = true
		go func() {
			// Network negotiation may run ahead of the RPC acknowledgement.
			// Do not signal readiness or read the microphone until both finish.
			if mediaAccepted(lifecycleCtx, mediaReady, accepted) {
				if onReady != nil {
					onReady()
				}
				sendPCMU(lifecycleCtx, input, localTrack, onFailure)
			}
		}()
		return nil
	}
	return offer, answer, closePeer, nil
}

func realtimeICEEvent(ctx context.Context, state webrtc.ICEConnectionState, onFailure func(error)) {
	if ctx.Err() != nil {
		return
	}
	switch state {
	case webrtc.ICEConnectionStateConnected, webrtc.ICEConnectionStateCompleted:
		recordRTStage(ctx, "ice_connected")
	case webrtc.ICEConnectionStateDisconnected:
		// ICE keeps probing the selected pair. Let it recover this call.
		recordRTStage(ctx, "ice_disconnected")
	case webrtc.ICEConnectionStateFailed:
		onFailure(rtNetworkFailed)
	}
}

func mediaAccepted(ctx context.Context, connected, accepted <-chan struct{}) bool {
	select {
	case <-connected:
	case <-ctx.Done():
		return false
	}
	select {
	case <-accepted:
		return ctx.Err() == nil
	case <-ctx.Done():
		return false
	}
}

// routeRTPeerNet avoids net.Interfaces/netlink on Android. The UDP dial below
// only asks the kernel for its selected local route; it sends no datagram.
// Pion uses the synthetic interface for ICE candidates and stdnet.Net for the
// actual UDP sockets.
type routeRTPeerNet struct {
	transport.Net
	interfaces []*transport.Interface
}

func newRTPeerNet() (transport.Net, error) {
	conn, err := net.Dial("udp4", "1.1.1.1:53")
	if err != nil {
		return nil, err
	}
	localAddr, ok := conn.LocalAddr().(*net.UDPAddr)
	_ = conn.Close()
	if !ok || localAddr.IP == nil || localAddr.IP.IsUnspecified() {
		return nil, errors.New("could not determine local UDP route")
	}
	localIP := append(net.IP(nil), localAddr.IP...)
	mask := net.CIDRMask(32, 32)
	if localIP.To4() == nil {
		mask = net.CIDRMask(128, 128)
	}
	iface := transport.NewInterface(net.Interface{
		Index: 1,
		Name:  "android-udp-route",
		Flags: net.FlagUp | net.FlagBroadcast | net.FlagMulticast,
	})
	iface.AddAddress(&net.IPNet{IP: localIP, Mask: mask})
	return &routeRTPeerNet{
		Net:        &stdnet.Net{},
		interfaces: []*transport.Interface{iface},
	}, nil
}

func (n *routeRTPeerNet) Interfaces() ([]*transport.Interface, error) {
	return n.interfaces, nil
}

func (n *routeRTPeerNet) InterfaceByIndex(index int) (*transport.Interface, error) {
	for _, iface := range n.interfaces {
		if iface.Index == index {
			return iface, nil
		}
	}
	return nil, errors.New("interface index not found")
}

func (n *routeRTPeerNet) InterfaceByName(name string) (*transport.Interface, error) {
	for _, iface := range n.interfaces {
		if iface.Name == name {
			return iface, nil
		}
	}
	return nil, errors.New("interface name not found")
}

// Discard leading near-silence while keeping a 300 ms pre-roll before speech.
// Require two active frames so a brief click cannot retain the whole backlog.
func trimConnectionSilence(file *os.File) {
	info, err := file.Stat()
	if err != nil {
		return
	}
	const preRoll = 15 * inputBytesPerFrame
	reader := bufio.NewReader(io.NewSectionReader(file, 0, info.Size()))
	var frame [inputBytesPerFrame]byte
	var offset int64
	var previousActive bool
	for {
		if _, err := io.ReadFull(reader, frame[:]); err != nil {
			break
		}
		active := activePCMFrame(frame[:])
		if active && previousActive {
			_, _ = file.Seek(max(0, offset-inputBytesPerFrame-preRoll), io.SeekStart)
			return
		}
		previousActive = active
		offset += inputBytesPerFrame
	}
	_, _ = file.Seek(max(0, offset-preRoll), io.SeekStart)
}

func activePCMFrame(frame []byte) bool {
	activeSamples := 0
	for i := 0; i+1 < len(frame); i += 2 {
		sample := int16(binary.LittleEndian.Uint16(frame[i:]))
		if sample > 120 || sample < -120 {
			activeSamples++
			if activeSamples >= 8 {
				return true
			}
		}
	}
	return false
}

func sendPCMU(ctx context.Context, input io.Reader, track *webrtc.TrackLocalStaticSample, onFailure func(error)) {
	var live *livePCM
	if file, ok := input.(*os.File); ok {
		trimConnectionSilence(file)
		pos, err := file.Seek(0, io.SeekCurrent)
		if err != nil {
			onFailure(rtMediaInputFailed)
			return
		}
		live = &livePCM{file: file, pos: pos}
	}
	pcmBytes := make([]byte, inputBytesPerFrame)
	pcmu := make([]byte, pcmuSamplesPerFrame)
	nextSend := time.Now()
	var writeFailureSince time.Time
	firstPacket, firstVoice := true, true
	// Read at the send deadline. Reading immediately after sending the
	// previous packet injects silence when the recorder is still writing.
	for waitUntil(ctx, nextSend) {
		var n int
		var err error
		if live != nil {
			n, err = live.readFrame(ctx, pcmBytes)
		} else {
			n, err = io.ReadFull(input, pcmBytes)
		}
		if err != nil && err != io.ErrUnexpectedEOF && err != io.EOF {
			if ctx.Err() == nil {
				onFailure(rtMediaInputFailed)
			}
			return
		}
		// The microphone PCM file may be tailed while another process appends
		// samples. A temporary EOF is silence, not end-of-session.
		if n < len(pcmBytes) {
			clear(pcmBytes[n:])
		}
		for i := range pcmu {
			a := int16(binary.LittleEndian.Uint16(pcmBytes[i*4 : i*4+2]))
			b := int16(binary.LittleEndian.Uint16(pcmBytes[i*4+2 : i*4+4]))
			pcmu[i] = linearToMuLaw((int32(a) + int32(b)) / 2)
		}
		if ctx.Err() != nil {
			return
		}
		if writeErr := track.WriteSample(media.Sample{Data: pcmu, Duration: audioFrameDuration}); writeErr != nil {
			// A write can fail before ICE notices lost connectivity. Keep
			// sending on the same peer while ICE probes the selected pair.
			if writeFailureSince.IsZero() {
				writeFailureSince = time.Now()
				recordRTStage(ctx, "rtp_write_interrupted")
			}
			if time.Since(writeFailureSince) >= 30*time.Second && ctx.Err() == nil {
				onFailure(rtNetworkFailed)
				return
			}
		} else {
			if !writeFailureSince.IsZero() {
				writeFailureSince = time.Time{}
				recordRTStage(ctx, "rtp_write_resumed")
			}
			if firstPacket {
				recordRTStage(ctx, "first_input_packet")
				firstPacket = false
			}
			if firstVoice && activePCMFrame(pcmBytes) {
				recordRTStage(ctx, "first_voiced_packet")
				firstVoice = false
			}
		}
		nextSend = nextAudioDeadline(nextSend, time.Now())
	}
}

func receivePCMU(ctx context.Context, track *webrtc.TrackRemote, output io.Writer, onFailure func(error)) {
	previous := int16(0)
	pcmBytes := make([]byte, pcmuSamplesPerFrame*3*2)
	play := func(payload []byte) error {
		size := len(payload) * 3 * 2
		if size > len(pcmBytes) {
			// The negotiated codec doesn't require a 20 ms receive packet.
			pcmBytes = make([]byte, size)
		}
		buf := pcmBytes[:size]
		for i, encoded := range payload {
			sample := muLawToLinear(encoded)
			delta := int32(sample) - int32(previous)
			upsampled := [3]int16{
				int16(int32(previous) + delta/3),
				int16(int32(previous) + (2*delta)/3),
				sample,
			}
			for j, value := range upsampled {
				binary.LittleEndian.PutUint16(buf[(i*3+j)*2:], uint16(value))
			}
			previous = sample
		}
		return writeAll(output, buf)
	}
	var queue replyPackets
	var deadline time.Time
	for ctx.Err() == nil {
		if deadline != queue.deadline {
			deadline = queue.deadline
			if err := track.SetReadDeadline(deadline); err != nil {
				if ctx.Err() == nil {
					onFailure(rtMediaOutputFailed)
				}
				return
			}
		}
		packet, _, err := track.ReadRTP()
		if ctx.Err() != nil {
			return
		}
		var timeout net.Error
		switch {
		case err == nil:
			err = queue.push(packet.SequenceNumber, packet.Payload, play)
		case !deadline.IsZero() && errors.As(err, &timeout) && timeout.Timeout():
			err = queue.flush(play)
		default:
			onFailure(rtMediaOutputFailed)
			return
		}
		if err != nil {
			if errors.Is(err, rtPlaybackLimit) {
				onFailure(rtPlaybackLimit)
			} else {
				onFailure(rtPlaybackIO)
			}
			return
		}
	}
}

func waitUntil(ctx context.Context, deadline time.Time) bool {
	wait := time.Until(deadline)
	if wait <= 0 {
		return ctx.Err() == nil
	}
	timer := time.NewTimer(wait)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func writeAll(w io.Writer, data []byte) error {
	for len(data) > 0 {
		n, err := w.Write(data)
		if n > 0 {
			data = data[n:]
		}
		if err != nil {
			return err
		}
		if n == 0 {
			return io.ErrShortWrite
		}
	}
	return nil
}

func linearToMuLaw(sample int32) byte {
	const (
		bias = int32(0x84)
		clip = int32(32635)
	)
	sign := byte(0)
	if sample < 0 {
		sign = 0x80
		sample = -sample
	}
	if sample > clip {
		sample = clip
	}
	sample += bias

	segmentEnds := [...]int32{0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF, 0x3FFF, 0x7FFF}
	segment := 0
	for segment < len(segmentEnds)-1 && sample > segmentEnds[segment] {
		segment++
	}
	mantissa := byte((sample >> (segment + 3)) & 0x0F)
	return ^(sign | byte(segment<<4) | mantissa)
}

func muLawToLinear(encoded byte) int16 {
	u := ^encoded
	t := (int32(u&0x0F) << 3) + 0x84
	t <<= (u & 0x70) >> 4
	if u&0x80 != 0 {
		t = 0x84 - t
	} else {
		t -= 0x84
	}
	return int16(t)
}
