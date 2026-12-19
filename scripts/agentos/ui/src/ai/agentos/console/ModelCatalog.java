package ai.agentos.console;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

final class ModelCatalog {
    static final String AUTO = "auto";
    static final ModelCatalog EMPTY = new ModelCatalog(Collections.emptyList(), AUTO, AUTO, "default");

    final List<Model> models;
    final String selected;
    final String selectedEffort, speed;

    private ModelCatalog(List<Model> models, String selected, String effort, String speed) {
        this.speed = speed.isEmpty() ? "default" : speed;
        this.models = Collections.unmodifiableList(models);
        this.selected = selected;
        this.selectedEffort = effort.isEmpty() ? AUTO : effort;
    }

    static ModelCatalog read(File file) throws IOException {
        try {
            String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            JSONObject document = new JSONObject(content);
            JSONArray entries = document.getJSONArray("models");
            List<Model> models = new ArrayList<>();
            for (int index = 0; index < entries.length(); index++) {
                JSONObject entry = entries.optJSONObject(index);
                if (entry == null) continue;
                String id = identifier(entry, "id");
                if (id.isEmpty() || id.equals(AUTO) || find(models, id) != null) continue;
                String name = string(entry, "displayName");
                models.add(new Model(id, name.isEmpty() ? id : name, string(entry, "description"),
                        entry.optBoolean("isDefault", false), entry));
            }
            String selected = identifier(document, "selected");
            return new ModelCatalog(models, selected.isEmpty() ? AUTO : selected, identifier(document, "selectedEffort"), identifier(document, "selectedSpeed"));
        } catch (NoSuchFileException ignored) {
            return EMPTY;
        } catch (JSONException error) {
            throw new IOException("Invalid model catalog", error);
        }
    }

    Model selectedModel() {
        return find(models, selected);
    }

    Model defaultModel() {
        for (Model model : models) if (model.isDefault) return model;
        return null;
    }

    private static Model find(List<Model> models, String id) {
        for (Model model : models) if (model.id.equals(id)) return model;
        return null;
    }

    private static String string(JSONObject object, String key) {
        Object value = object.opt(key);
        return value instanceof String ? ((String) value).trim() : "";
    }

    private static String identifier(JSONObject object, String key) {
        String value = string(object, key);
        return value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 ? "" : value;
    }

    @Override public boolean equals(Object value) {
        if (!(value instanceof ModelCatalog)) return false;
        ModelCatalog other = (ModelCatalog) value;
        return speed.equals(other.speed) && selected.equals(other.selected) && selectedEffort.equals(other.selectedEffort) && models.equals(other.models);
    }

    @Override public int hashCode() {
        return Objects.hash(speed, selected, selectedEffort, models);
    }

    static final class Model {
        final String id;
        final String name;
        final String description;
        final boolean isDefault;
        final List<String> speeds = new ArrayList<>();
        final List<String> efforts = new ArrayList<>();
        final String defaultEffort;

        Model(String id, String name, String description, boolean isDefault, JSONObject entry) {
            this.id = id;
            this.name = name;
            this.description = description;
            this.isDefault = isDefault;
            this.defaultEffort = identifier(entry, "defaultReasoningEffort");
            speeds.add("default");
            JSONArray tiers = entry.optJSONArray("serviceTiers");
            for (int i=0; tiers != null && i<tiers.length(); i++) {
                JSONObject tier = tiers.optJSONObject(i);
                if (tier == null) continue;
                String key = identifier(tier, "id");
                if (("priority".equals(key) || "ultrafast".equals(key)) && !speeds.contains(key)) speeds.add(key);
            }
            JSONArray values = entry.optJSONArray("supportedReasoningEfforts");
            for (int i = 0; values != null && i < values.length(); i++) {
                JSONObject value = values.optJSONObject(i);
                if (value == null) continue;
                String option = identifier(value, "reasoningEffort");
                if (!option.isEmpty() && !AUTO.equals(option) && !efforts.contains(option)) efforts.add(option);
            }
        }

        @Override public boolean equals(Object value) {
            if (!(value instanceof Model)) return false;
            Model other = (Model) value;
            return id.equals(other.id) && name.equals(other.name) && description.equals(other.description)
                    && isDefault == other.isDefault && speeds.equals(other.speeds) && efforts.equals(other.efforts) && defaultEffort.equals(other.defaultEffort);
        }

        @Override public int hashCode() {
            return Objects.hash(id, name, description, isDefault, speeds, efforts, defaultEffort);
        }
    }
}
