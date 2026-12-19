package main

import (
	"encoding/json"
	"fmt"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

const (
	automaticModel  = "auto"
	automaticEffort = "auto"
	maxModels       = 100
	modelStateFile  = ".model-state.json"
)

var (
	modelIDPattern         = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$`)
	reasoningEffortPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$`)
	modelFamilyPattern     = regexp.MustCompile(`(?i)^gpt-([0-9]+(?:\.[0-9]+)*)[-_](astra|sol|terra|luna)(?:$|[-_])`)
)

type reasoningEffortOption struct {
	ReasoningEffort string `json:"reasoningEffort"`
	Description     string `json:"description"`
}

type serviceTier struct {
	ID string `json:"id"`
}
type publicModel struct {
	ServiceTiers              []serviceTier           `json:"serviceTiers,omitempty"`
	ID                        string                  `json:"id"`
	DisplayName               string                  `json:"displayName"`
	Description               string                  `json:"description"`
	IsDefault                 bool                    `json:"isDefault"`
	SupportedReasoningEfforts []reasoningEffortOption `json:"supportedReasoningEfforts"`
	DefaultReasoningEffort    string                  `json:"defaultReasoningEffort"`
}

type codexModel struct {
	publicModel
	Model  string `json:"model"`
	Hidden bool   `json:"hidden,omitempty"`
}

type modelState struct {
	Models         []codexModel `json:"models"`
	Selected       string       `json:"selected"`
	SelectedEffort string       `json:"selectedEffort"`
	SelectedSpeed  string       `json:"selectedSpeed,omitempty"`
}

func loadModels(dir string) modelState {
	empty := modelState{Selected: automaticModel, SelectedEffort: automaticEffort}
	data, err := readConsoleFile(filepath.Join(dir, modelStateFile), 1024*1024)
	if err != nil {
		return empty
	}
	var saved modelState
	if err := json.Unmarshal(data, &saved); err != nil {
		return empty
	}
	if err := saved.replaceCatalog(saved.Models); err != nil {
		return empty
	}
	return saved
}

func (state *modelState) replaceCatalog(models []codexModel) error {
	if len(models) > maxModels {
		return fmt.Errorf("model catalog exceeds its size limit")
	}
	clean := make([]codexModel, 0, len(models))
	seen := make(map[string]bool)
	defaults := 0
	for _, model := range models {
		if model.Hidden || !validModelID(model.ID) || !validModelID(model.Model) {
			continue
		}
		if seen[model.ID] {
			return fmt.Errorf("model catalog contains duplicate IDs")
		}
		seen[model.ID] = true
		model.DisplayName = modelPickerText(model.DisplayName, 120)
		if model.DisplayName == "" {
			model.DisplayName = model.ID
		}
		model.Description = modelPickerText(model.Description, 400)
		model.cleanReasoningEfforts()
		if model.IsDefault {
			defaults++
		}
		clean = append(clean, model)
	}
	if len(clean) == 0 || defaults != 1 {
		return fmt.Errorf("model catalog has no unique visible default")
	}
	state.Models = clean
	if !state.isPickerChoice(state.Selected) {
		state.Selected = automaticModel
	}
	state.normalizeEffort()
	return nil
}

func modelFamilyVersion(model codexModel) (string, []int) {
	match := modelFamilyPattern.FindStringSubmatch(model.Model)
	if len(match) == 0 {
		match = modelFamilyPattern.FindStringSubmatch(model.ID)
	}
	if len(match) == 0 {
		return "", nil
	}
	var version []int
	for _, part := range strings.Split(match[1], ".") {
		number, err := strconv.Atoi(part)
		if err != nil {
			return "", nil
		}
		version = append(version, number)
	}
	return strings.ToLower(match[2]), version
}

func compareModelVersions(left, right []int) int {
	for i := 0; i < max(len(left), len(right)); i++ {
		var a, b int
		if i < len(left) {
			a = left[i]
		}
		if i < len(right) {
			b = right[i]
		}
		if a < b {
			return -1
		}
		if a > b {
			return 1
		}
	}
	return 0
}

func (state modelState) pickerModels() []codexModel {
	newest := make(map[string][]int)
	for _, model := range state.Models {
		family, version := modelFamilyVersion(model)
		if family != "" && (newest[family] == nil || compareModelVersions(version, newest[family]) > 0) {
			newest[family] = version
		}
	}
	visible := make([]codexModel, 0, len(state.Models))
	for _, model := range state.Models {
		family, version := modelFamilyVersion(model)
		if family == "" || compareModelVersions(version, newest[family]) == 0 {
			visible = append(visible, model)
		}
	}
	return visible
}

func (state modelState) isPickerChoice(id string) bool {
	if id == automaticModel {
		return true
	}
	for _, model := range state.pickerModels() {
		if model.ID == id {
			return true
		}
	}
	return false
}

func validModelID(value string) bool {
	return value != automaticModel && modelIDPattern.MatchString(value)
}

func validReasoningEffort(value string) bool {
	return value != automaticEffort && reasoningEffortPattern.MatchString(value)
}

func (model *codexModel) cleanReasoningEfforts() {
	options := make([]reasoningEffortOption, 0)
	seen := make(map[string]bool)
	for _, option := range model.SupportedReasoningEfforts {
		if !validReasoningEffort(option.ReasoningEffort) || seen[option.ReasoningEffort] {
			continue
		}
		option.Description = modelPickerText(option.Description, 160)
		seen[option.ReasoningEffort] = true
		options = append(options, option)
		if len(options) >= 10 {
			break
		}
	}
	model.SupportedReasoningEfforts = options
	if !validReasoningEffort(model.DefaultReasoningEffort) {
		model.DefaultReasoningEffort = ""
	}
}

func (model codexModel) supportsEffort(effort string) bool {
	for _, option := range model.SupportedReasoningEfforts {
		if option.ReasoningEffort == effort {
			return true
		}
	}
	return false
}

func modelPickerText(value string, limit int) string {
	text := []rune(cleanCodexText(value))
	if len(text) > limit {
		text = text[:limit]
	}
	return string(text)
}

func (state *modelState) selectModel(id string) error {
	if state.isPickerChoice(id) {
		state.Selected = id
		state.normalizeEffort()
		return nil
	}
	return fmt.Errorf("无法选择该模型，请刷新模型列表。")
}

func (state *modelState) selectEffort(effort string) error {
	if effort == automaticEffort || state.currentModel().supportsEffort(effort) {
		state.SelectedEffort = effort
		return nil
	}
	return fmt.Errorf("当前模型不支持该推理强度。")
}

func (state *modelState) selectSpeed(value string) error {
	if value == "default" {
		state.SelectedSpeed = ""
		return nil
	}
	for _, tier := range state.currentModel().ServiceTiers {
		if tier.ID == value && (value == "priority" || value == "ultrafast") {
			state.SelectedSpeed = value
			return nil
		}
	}
	return fmt.Errorf("当前模型不支持该速度，请重新选择。")
}
func (state *modelState) normalizeEffort() {
	if state.selectSpeed(state.SelectedSpeed) != nil {
		state.SelectedSpeed = ""
	}
	if !state.currentModel().supportsEffort(state.SelectedEffort) {
		state.SelectedEffort = automaticEffort
	}
}

func (state modelState) currentModel() codexModel {
	for _, model := range state.Models {
		if state.Selected == model.ID || (state.Selected == automaticModel && model.IsDefault) {
			return model
		}
	}
	return codexModel{}
}

func (state modelState) forTask(threadID string) string {
	if state.Selected == automaticModel && threadID == "" {
		return ""
	}
	return state.currentModel().Model
}

func (state modelState) effortForTask() string {
	model := state.currentModel()
	if model.supportsEffort(state.SelectedEffort) {
		return state.SelectedEffort
	}
	return model.DefaultReasoningEffort
}

func (state modelState) save(dir string) error {
	data, err := json.Marshal(state)
	if err != nil {
		return err
	}
	return writePrivateFile(dir, modelStateFile, data)
}

func (state modelState) publish(dir string) error {
	models := make([]publicModel, 0, len(state.Models))
	for _, model := range state.pickerModels() {
		models = append(models, model.publicModel)
	}
	data, err := json.Marshal(struct {
		Models         []publicModel `json:"models"`
		Selected       string        `json:"selected"`
		SelectedEffort string        `json:"selectedEffort"`
		SelectedSpeed  string        `json:"selectedSpeed,omitempty"`
	}{Models: models, Selected: state.Selected, SelectedEffort: state.SelectedEffort, SelectedSpeed: state.SelectedSpeed})
	if err != nil {
		return err
	}
	return writePrivateFile(dir, "models.json", append(data, '\n'))
}
