package main

import "time"

// ReadRTP delivers arrival order. Only wait when there is a gap. Don't add
// startup buffering to in-order speech or strand the last word on a short reply.
type replyPackets struct {
	started  bool
	next     uint16
	deadline time.Time
	waiting  map[uint16][]byte
}

func (q *replyPackets) push(seq uint16, payload []byte, play func([]byte) error) error {
	if !q.started {
		q.started, q.next = true, seq
	}
	switch delta := int16(seq - q.next); {
	case delta < 0:
		return nil // Late packet or duplicate, including across wraparound.
	case delta > 0:
		if q.waiting == nil {
			q.waiting = make(map[uint16][]byte, 3)
		}
		if q.deadline.IsZero() {
			q.deadline = time.Now().Add(30 * time.Millisecond)
		}
		q.waiting[seq] = payload
		if len(q.waiting) >= 3 || delta > 3 {
			return q.flush(play)
		}
		return nil
	}
	for {
		q.next++
		if len(payload) > 0 {
			if err := play(payload); err != nil {
				return err
			}
		}
		var ok bool
		payload, ok = q.waiting[q.next]
		if !ok {
			break
		}
		delete(q.waiting, q.next)
	}
	if len(q.waiting) == 0 {
		q.deadline = time.Time{}
	}
	return nil
}

// Move past packets that never arrived, draining any remaining gaps in
// sequence order without extending the deadline for the same burst.
func (q *replyPackets) flush(play func([]byte) error) error {
	for len(q.waiting) > 0 {
		var nearest uint16
		distance := ^uint16(0)
		for seq := range q.waiting {
			if d := seq - q.next; d < distance {
				distance, nearest = d, seq
			}
		}
		q.next = nearest
		payload := q.waiting[nearest]
		delete(q.waiting, nearest)
		if err := q.push(nearest, payload, play); err != nil {
			return err
		}
	}
	return nil
}
