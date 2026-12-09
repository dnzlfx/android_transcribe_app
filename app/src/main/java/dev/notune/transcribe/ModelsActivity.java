package dev.notune.transcribe;

import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;

import dev.notune.transcribe.cleanup.CleanupModeStore;
import dev.notune.transcribe.cleanup.CleanupModelStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Lets the user pick the speech model: the built-in Parakeet model (not in
 * F-Droid builds), or any transcribe.cpp GGUF model imported from a locally
 * downloaded file. Import goes through the system file picker (SAF), so the
 * app itself needs no internet or storage permission — download links are
 * only *shown* here and open in the browser. Without any model, the screen
 * leads through downloading the recommended one and importing it.
 *
 * The selection is stored as marker files in filesDir (same pattern as the
 * other settings), read by the Rust engine loader:
 *   - {@code active_model}: see {@link ModelStore}.
 *   - {@code model_language}: optional language hint for GGUF models.
 */
public class ModelsActivity extends AppCompatActivity {
    private static final String TAG = "ModelsActivity";
    private static final int REQ_PICK_MODEL = 301;
    /** Keep this much free space beyond the model file itself. */
    private static final long FREE_SPACE_MARGIN = 64L * 1024 * 1024;

    static {
        try {
            System.loadLibrary("c++_shared");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Failed to load c++_shared", e);
        }
        System.loadLibrary("android_transcribe_app");
    }

    /** One entry in the curated download list. Names are proper nouns and stay
     *  untranslated; descriptions are string resources so they localize. */
    private static final class ModelLink {
        final String name;
        final int descRes;
        final String size;
        final String url;

        ModelLink(String name, int descRes, String size, String url) {
            this.name = name;
            this.descRes = descRes;
            this.size = size;
            this.url = url;
        }
    }

    private static final ModelLink[] MODEL_LINKS = {
            new ModelLink("Parakeet TDT 110M", R.string.model_desc_parakeet110m, "135 MB",
                    "https://huggingface.co/handy-computer/parakeet-tdt_ctc-110m-gguf/resolve/main/parakeet-tdt_ctc-110m-Q8_0.gguf"),
            new ModelLink("SenseVoice Small", R.string.model_desc_sensevoice, "241 MB",
                    "https://huggingface.co/handy-computer/SenseVoiceSmall-gguf/resolve/main/SenseVoiceSmall-Q8_0.gguf"),
            new ModelLink("Whisper Small", R.string.model_desc_whisper_small, "257 MB",
                    "https://huggingface.co/handy-computer/whisper-small-gguf/resolve/main/whisper-small-Q8_0.gguf"),
            new ModelLink("Nemotron 3.5 Streaming 0.6B", R.string.model_desc_nemotron, "473 MB",
                    "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/main/nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf"),
            new ModelLink("Parakeet TDT 0.6B v3 Q8", R.string.model_desc_parakeet_v3_q8, "740 MB",
                    "https://huggingface.co/handy-computer/parakeet-tdt-0.6b-v3-gguf/resolve/main/parakeet-tdt-0.6b-v3-Q8_0.gguf"),
            new ModelLink("Whisper Large-v3-Turbo", R.string.model_desc_whisper_turbo, "845 MB",
                    "https://huggingface.co/handy-computer/whisper-large-v3-turbo-gguf/resolve/main/whisper-large-v3-turbo-Q8_0.gguf"),
            new ModelLink("huggingface.co/handy-computer", R.string.model_desc_browse, "",
                    "https://huggingface.co/handy-computer"),
    };

    private LinearLayout modelList;
    private TextView statusText;
    private View importArea;
    private ProgressBar importBar;
    private TextView importText;
    private Button importButton;
    private Spinner languageSpinner;
    private Button cleanupImportButton;
    private Button cleanupDeleteButton;
    private MaterialSwitch cleanupSwitch;
    private TextView cleanupStatus;
    private Button cleanupModeButton;
    private Button cleanupPairsButton;
    private Button cleanupNewModeButton;
    private Button cleanupEditModeButton;
    private Button cleanupDeleteModeButton;

    private final ActivityResultLauncher<String[]> cleanupPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                    uri -> cleanupPickResult(uri));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_models);

        modelList = findViewById(R.id.model_list);
        statusText = findViewById(R.id.txt_model_status);
        importArea = findViewById(R.id.import_area);
        importBar = findViewById(R.id.import_progress);
        importText = findViewById(R.id.txt_import);
        importButton = findViewById(R.id.btn_import);
        languageSpinner = findViewById(R.id.spinner_language);

        importButton.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_PICK_MODEL);
        });

        findViewById(R.id.btn_model_links).setOnClickListener(v -> showLinksDialog());
        findViewById(R.id.btn_download_recommended).setOnClickListener(v ->
                openInBrowser(ModelStore.RECOMMENDED_URL));
        if (!ModelStore.hasBuiltinModel(this)) {
            ((TextView) findViewById(R.id.txt_models_desc)).setText(R.string.models_desc_no_builtin);
        }

        setupLanguageSpinner();
        setupThreadsSpinner();
        setupCleanup();

        com.google.android.material.materialswitch.MaterialSwitch translateSwitch =
                findViewById(R.id.switch_translate);
        translateSwitch.setChecked(!readConfig("model_translate").isEmpty());
        translateSwitch.setOnCheckedChangeListener((btn, checked) -> {
            writeConfig("model_translate", checked ? "1" : "");
            setStatus(getString(R.string.models_loading));
            reloadModelNative(this);
        });

        refreshList();
    }

    // --- Language selection -------------------------------------------------

    /**
     * Locales offered in the language dropdown. The empty tag is the model's
     * automatic mode; display names come from {@link Locale#getDisplayName()},
     * so they follow the device language without needing translations. Tags a
     * model doesn't support are degraded by the engine at run time.
     */
    private static final String[] LANGUAGE_TAGS = {
            "", "bg-BG", "hr-HR", "cs-CZ", "da-DK", "nl-NL", "en-US", "en-GB",
            "et-EE", "fi-FI", "fr-FR", "de-DE", "el-GR", "hu-HU", "it-IT",
            "lv-LV", "lt-LT", "mt-MT", "pl-PL", "pt-PT", "pt-BR", "ro-RO",
            "ru-RU", "sk-SK", "sl-SI", "es-ES", "sv-SE", "uk-UA",
            "ar-SA", "zh-CN", "hi-IN", "ja-JP", "ko-KR", "tr-TR",
    };

    private void setupLanguageSpinner() {
        String stored = readConfig("model_language");

        List<String> tags = new ArrayList<>(Arrays.asList(LANGUAGE_TAGS));
        // A value from an older version (free-text field) stays selectable.
        if (!stored.isEmpty() && !tags.contains(stored)) {
            tags.add(stored);
        }

        List<String> labels = new ArrayList<>(tags.size());
        for (String tag : tags) {
            labels.add(tag.isEmpty()
                    ? getString(R.string.models_language_auto)
                    : Locale.forLanguageTag(tag).getDisplayName() + " (" + tag + ")");
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        languageSpinner.setAdapter(adapter);
        languageSpinner.setSelection(Math.max(0, tags.indexOf(stored)), false);
        languageSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String tag = tags.get(position);
                if (tag.equals(readConfig("model_language"))) return;
                writeConfig("model_language", tag);
                snackbar(getString(R.string.models_language_saved));
                setStatus(getString(R.string.models_loading));
                reloadModelNative(ModelsActivity.this);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    // --- Inference threads --------------------------------------------------

    /**
     * CPU thread count for inference, stored in {@code model_threads}. Empty =
     * automatic (the engine derives it from the CPU topology). Offered values
     * cover the realistic range on phones; the engine treats anything invalid
     * as automatic.
     */
    private void setupThreadsSpinner() {
        Spinner spinner = findViewById(R.id.spinner_threads);
        String stored = readConfig("model_threads");

        List<String> values = new ArrayList<>(
                Arrays.asList("", "1", "2", "3", "4", "5", "6", "8"));
        if (!stored.isEmpty() && !values.contains(stored)) {
            values.add(stored);
        }

        List<String> labels = new ArrayList<>(values.size());
        for (String v : values) {
            labels.add(v.isEmpty() ? getString(R.string.models_threads_auto) : v);
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(Math.max(0, values.indexOf(stored)), false);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String value = values.get(position);
                if (value.equals(readConfig("model_threads"))) return;
                writeConfig("model_threads", value);
                setStatus(getString(R.string.models_loading));
                reloadModelNative(ModelsActivity.this);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    // --- Model list -------------------------------------------------------

    private String readConfig(String name) {
        File f = new File(getFilesDir(), name);
        if (!f.exists()) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    private void writeConfig(String name, String value) {
        File f = new File(getFilesDir(), name);
        if (value == null || value.isEmpty()) {
            f.delete();
            return;
        }
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.e(TAG, "Failed to write " + name, e);
        }
    }

    private void refreshList() {
        modelList.removeAllViews();
        String active = ModelStore.ensureValidSelection(this);
        List<String> names = ModelStore.importedModels(this);
        boolean builtin = ModelStore.hasBuiltinModel(this);

        findViewById(R.id.no_model_area).setVisibility(
                builtin || !names.isEmpty() ? View.GONE : View.VISIBLE);

        if (builtin) {
            addModelRow(getString(R.string.models_builtin),
                    getString(R.string.models_builtin_sub), null, active.isEmpty());
        }
        for (String name : names) {
            String size = Formatter.formatShortFileSize(
                    this, new File(ModelStore.modelsDir(this), name).length());
            addModelRow(name, size, name, name.equals(active));
        }
    }

    /** Adds one selectable row; {@code fileName} is null for the built-in model. */
    private void addModelRow(String title, String subtitle, String fileName, boolean checked) {
        View row = getLayoutInflater().inflate(R.layout.item_model, modelList, false);
        ((TextView) row.findViewById(R.id.txt_model_name)).setText(title);
        ((TextView) row.findViewById(R.id.txt_model_sub)).setText(subtitle);

        RadioButton radio = row.findViewById(R.id.radio_model);
        radio.setChecked(checked);
        row.setOnClickListener(v -> {
            if (!checked) selectModel(fileName);
        });

        ImageButton delete = row.findViewById(R.id.btn_model_delete);
        if (fileName != null) {
            delete.setOnClickListener(v -> confirmDelete(fileName));
        } else {
            delete.setVisibility(View.GONE);
        }

        modelList.addView(row);
    }

    private void selectModel(String fileNameOrNull) {
        ModelStore.setActiveModel(this, fileNameOrNull);
        refreshList();
        setStatus(getString(R.string.models_loading));
        reloadModelNative(this);
    }

    private void confirmDelete(String fileName) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_delete)
                .setMessage(getString(R.string.models_delete_confirm, fileName))
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    new File(ModelStore.modelsDir(this), fileName).delete();
                    if (fileName.equals(ModelStore.activeModel(this))) {
                        selectModel(null);
                    } else {
                        refreshList();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // --- Text cleanup model -------------------------------------------------

    private void setupCleanup() {
        cleanupImportButton = findViewById(R.id.btn_cleanup_import);
        cleanupDeleteButton = findViewById(R.id.btn_cleanup_delete);
        cleanupSwitch = findViewById(R.id.switch_cleanup);
        cleanupStatus = findViewById(R.id.txt_cleanup_status);
        cleanupModeButton = findViewById(R.id.btn_cleanup_mode);
        cleanupPairsButton = findViewById(R.id.btn_cleanup_pairs);
        cleanupNewModeButton = findViewById(R.id.btn_cleanup_new_mode);
        cleanupEditModeButton = findViewById(R.id.btn_cleanup_edit_mode);
        cleanupDeleteModeButton = findViewById(R.id.btn_cleanup_delete_mode);

        cleanupImportButton.setOnClickListener(v -> cleanupPicker.launch(new String[]{"*/*"}));
        cleanupDeleteButton.setOnClickListener(v -> confirmCleanupDelete());
        cleanupModeButton.setOnClickListener(v -> showCleanupModeDialog());
        cleanupPairsButton.setOnClickListener(v -> showCleanupPairsDialog());
        cleanupNewModeButton.setOnClickListener(v -> showNewCleanupModeDialog());
        cleanupEditModeButton.setOnClickListener(v -> showEditCleanupModeDialog());
        cleanupDeleteModeButton.setOnClickListener(v -> confirmCleanupModeDelete());
        CleanupModeStore.ensureBuiltins(this);
        refreshCleanup();
    }

    private void refreshCleanup() {
        boolean present = CleanupModelStore.exists(this);
        cleanupSwitch.setOnCheckedChangeListener(null);
        cleanupSwitch.setEnabled(present);
        cleanupSwitch.setChecked(present && CleanupModelStore.isEnabled(this));
        cleanupSwitch.setOnCheckedChangeListener((btn, checked) -> {
            CleanupModelStore.setEnabled(this, checked);
            refreshCleanup();
        });
        cleanupDeleteButton.setEnabled(present);
        cleanupStatus.setText(present
                ? getString(R.string.cleanup_model_present,
                        Formatter.formatShortFileSize(this, CleanupModelStore.file(this).length()))
                : getString(R.string.cleanup_no_model));

        boolean enabled = present && CleanupModelStore.isEnabled(this);
        String mode = CleanupModeStore.active(this);
        boolean userMode = !CleanupModeStore.isBuiltin(mode);
        cleanupModeButton.setText(CleanupModeStore.name(this, mode));
        cleanupModeButton.setEnabled(enabled);
        cleanupPairsButton.setEnabled(enabled);
        cleanupNewModeButton.setEnabled(enabled);
        cleanupEditModeButton.setEnabled(enabled);
        cleanupDeleteModeButton.setVisibility(userMode ? View.VISIBLE : View.GONE);
        cleanupDeleteModeButton.setEnabled(enabled && userMode);
    }

    private void cleanupPickResult(Uri uri) {
        if (uri == null) return;
        cleanupImportButton.setEnabled(false);
        new Thread(() -> {
            boolean ok = CleanupModelStore.importFrom(getApplicationContext(), uri);
            runOnUiThread(() -> {
                cleanupImportButton.setEnabled(true);
                snackbar(getString(ok ? R.string.cleanup_import_done : R.string.cleanup_import_failed));
                refreshCleanup();
            });
        }, "cleanup-model-import").start();
    }

    private void confirmCleanupDelete() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_delete)
                .setMessage(R.string.cleanup_delete_confirm)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    CleanupModelStore.delete(this);
                    refreshCleanup();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // --- Cleanup modes -----------------------------------------------------

    private void showCleanupModeDialog() {
        List<String> ids = CleanupModeStore.ids(this);
        String[] labels = new String[ids.size()];
        for (int i = 0; i < ids.size(); i++) labels[i] = CleanupModeStore.name(this, ids.get(i));
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_mode_title)
                .setSingleChoiceItems(labels, ids.indexOf(CleanupModeStore.active(this)),
                        (dialog, which) -> {
                            CleanupModeStore.setActive(this, ids.get(which));
                            refreshCleanup();
                            dialog.dismiss();
                        })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Replacement rules of the active mode: one row per rule, plus "add". */
    private void showCleanupPairsDialog() {
        String mode = CleanupModeStore.active(this);
        List<String[]> rules = new ArrayList<>(CleanupModeStore.pairs(this, mode));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        bindCleanupPairs(box, mode, rules);

        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.cleanup_pairs_title, CleanupModeStore.name(this, mode)))
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void bindCleanupPairs(LinearLayout box, String mode, List<String[]> rules) {
        box.removeAllViews();
        for (int i = 0; i < rules.size(); i++) {
            final int index = i;
            String[] rule = rules.get(i);
            View row = getLayoutInflater().inflate(R.layout.item_cleanup_pair, box, false);
            ((TextView) row.findViewById(R.id.txt_cleanup_pair))
                    .setText(rule[0] + " => " + rule[1]);
            row.findViewById(R.id.btn_cleanup_pair_edit)
                    .setOnClickListener(v -> editCleanupPair(box, mode, rules, index));
            row.findViewById(R.id.btn_cleanup_pair_delete).setOnClickListener(v -> {
                rules.remove(index);
                CleanupModeStore.setPairs(this, mode, rules);
                bindCleanupPairs(box, mode, rules);
            });
            box.addView(row);
        }
        Button add = new Button(this);
        add.setText(R.string.cleanup_pair_add);
        add.setOnClickListener(v -> editCleanupPair(box, mode, rules, -1));
        box.addView(add);
    }

    /** Adds ({@code index < 0}) or edits one rule; malformed input stays in the dialog. */
    private void editCleanupPair(LinearLayout box, String mode, List<String[]> rules, int index) {
        EditText input = new EditText(this);
        input.setHint(R.string.cleanup_hint_pair);
        input.setSingleLine(true);
        if (index >= 0) input.setText(rules.get(index)[0] + " => " + rules.get(index)[1]);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(index >= 0 ? R.string.cleanup_pair_edit : R.string.cleanup_pair_add)
                .setView(input)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String[] rule = CleanupModeStore.parsePair(input.getText().toString());
            if (rule == null) {
                input.setError(getString(R.string.cleanup_err_pair_format));
                return;
            }
            if (index >= 0) {
                rules.set(index, rule);
            } else {
                rules.add(rule);
            }
            CleanupModeStore.setPairs(this, mode, rules);
            dialog.dismiss();
            bindCleanupPairs(box, mode, rules);
        });
    }

    private void showNewCleanupModeDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);

        EditText idInput = new EditText(this);
        idInput.setHint(R.string.cleanup_hint_id);
        idInput.setSingleLine(true);
        EditText nameInput = new EditText(this);
        nameInput.setHint(R.string.cleanup_hint_name);
        nameInput.setSingleLine(true);
        EditText instructionInput = new EditText(this);
        instructionInput.setHint(R.string.cleanup_hint_instruction);
        instructionInput.setMinLines(3);
        instructionInput.setGravity(Gravity.TOP | Gravity.START);
        box.addView(idInput);
        box.addView(nameInput);
        box.addView(instructionInput);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_new_mode_title)
                .setView(box)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String id = idInput.getText().toString().trim();
            if (!id.matches("[a-z0-9_]{1,32}")) {
                idInput.setError(getString(R.string.cleanup_err_id_invalid));
                return;
            }
            if (CleanupModeStore.ids(this).contains(id)) {
                idInput.setError(getString(R.string.cleanup_err_id_taken));
                return;
            }
            String name = nameInput.getText().toString();
            String instruction = instructionInput.getText().toString();
            if (name.trim().isEmpty()) {
                nameInput.setError(getString(R.string.cleanup_err_required));
                return;
            }
            if (instruction.trim().isEmpty()) {
                instructionInput.setError(getString(R.string.cleanup_err_required));
                return;
            }
            if (!CleanupModeStore.create(this, id, name, instruction)) {
                idInput.setError(getString(R.string.cleanup_err_id_taken));
                return;
            }
            CleanupModeStore.setActive(this, id);
            refreshCleanup();
            dialog.dismiss();
        });
    }

    /** Built-in instructions are read-only; their pairs stay editable. */
    private void showEditCleanupModeDialog() {
        String mode = CleanupModeStore.active(this);
        boolean builtin = CleanupModeStore.isBuiltin(mode);

        EditText input = new EditText(this);
        input.setMinLines(4);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setText(CleanupModeStore.instruction(this, mode));
        input.setEnabled(!builtin);

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_edit_mode_title)
                .setMessage(builtin ? getString(R.string.cleanup_builtin_readonly) : null)
                .setView(input)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        if (builtin) return;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            CleanupModeStore.setInstruction(this, mode, input.getText().toString());
            refreshCleanup();
            dialog.dismiss();
        });
    }

    private void confirmCleanupModeDelete() {
        String mode = CleanupModeStore.active(this);
        if (CleanupModeStore.isBuiltin(mode)) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.cleanup_delete_mode)
                .setMessage(R.string.cleanup_delete_mode_confirm)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    CleanupModeStore.delete(this, mode);
                    CleanupModeStore.setActive(this, "base");
                    refreshCleanup();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // --- Download links ----------------------------------------------------

    private void showLinksDialog() {
        // Without a bundled model, the model other builds bundle comes first.
        List<ModelLink> links = new ArrayList<>();
        if (!ModelStore.hasBuiltinModel(this)) {
            links.add(new ModelLink(ModelStore.RECOMMENDED_NAME, R.string.model_desc_recommended,
                    ModelStore.RECOMMENDED_SIZE, ModelStore.RECOMMENDED_URL));
        }
        links.addAll(Arrays.asList(MODEL_LINKS));

        ArrayAdapter<ModelLink> adapter = new ArrayAdapter<ModelLink>(
                this, R.layout.item_model_link, links) {
            @Override
            public View getView(int position, View convertView, android.view.ViewGroup parent) {
                View row = convertView != null ? convertView
                        : getLayoutInflater().inflate(R.layout.item_model_link, parent, false);
                ModelLink link = links.get(position);
                ((TextView) row.findViewById(R.id.txt_link_name)).setText(link.name);
                ((TextView) row.findViewById(R.id.txt_link_size)).setText(link.size);
                ((TextView) row.findViewById(R.id.txt_link_desc)).setText(link.descRes);
                return row;
            }
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.models_links_title)
                .setAdapter(adapter, (d, which) -> openInBrowser(links.get(which).url))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void openInBrowser(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (android.content.ActivityNotFoundException e) {
            snackbar(getString(R.string.models_no_browser));
        }
    }

    // --- Import ------------------------------------------------------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MODEL || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;

        String name = queryDisplayName(uri);
        long size = querySize(uri);

        if (name == null || !ModelStore.isGguf(name)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.models_import_bad_title)
                    .setMessage(R.string.models_import_bad_body)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }
        if (size > 0 && getFilesDir().getUsableSpace() < size + FREE_SPACE_MARGIN) {
            snackbar(getString(R.string.models_import_no_space));
            return;
        }

        importModel(uri, name, size);
    }

    private void importModel(Uri uri, String name, long size) {
        importButton.setEnabled(false);
        importArea.setVisibility(View.VISIBLE);
        importBar.setIndeterminate(size <= 0);
        importBar.setMax(100);
        importBar.setProgress(0);
        importText.setText(getString(R.string.models_importing, name));

        File dest = new File(ModelStore.modelsDir(this), name);
        File tmp = new File(ModelStore.modelsDir(this), name + ".part");

        new Thread(() -> {
            boolean ok = false;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1024 * 1024];
                long copied = 0;
                int read;
                while (in != null && (read = in.read(buf)) != -1) {
                    out.write(buf, 0, read);
                    copied += read;
                    if (size > 0) {
                        int pct = (int) (copied * 100 / size);
                        runOnUiThread(() -> importBar.setProgress(pct));
                    }
                }
                ok = true;
            } catch (IOException e) {
                Log.e(TAG, "Model import failed", e);
            }

            boolean success = ok && tmp.renameTo(dest);
            if (!success) tmp.delete();
            runOnUiThread(() -> {
                importButton.setEnabled(true);
                importArea.setVisibility(View.GONE);
                if (success) {
                    snackbar(getString(R.string.models_import_done, name));
                    String before = ModelStore.activeModel(this);
                    refreshList();
                    // Without a bundled model, the first import becomes active.
                    if (!before.equals(ModelStore.activeModel(this))) {
                        setStatus(getString(R.string.models_loading));
                        reloadModelNative(this);
                    }
                } else {
                    snackbar(getString(R.string.models_import_failed));
                }
            });
        }, "model-import").start();
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query display name", e);
        }
        return uri.getLastPathSegment();
    }

    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to query size", e);
        }
        return -1;
    }

    private void snackbar(String message) {
        Snackbar.make(findViewById(android.R.id.content), message, Snackbar.LENGTH_LONG).show();
    }

    /** Shows engine status below the list; empty hides it. */
    private void setStatus(String status) {
        statusText.setText(status);
        statusText.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // Called from Rust with load progress ("Loading model...", "Ready", "Error: ...").
    // Having no model at all is explained by the no-model hint instead.
    public void onStatusUpdate(String status) {
        runOnUiThread(() -> setStatus(ModelStore.NO_MODEL_STATUS.equals(status) ? "" : status));
    }

    private native void reloadModelNative(ModelsActivity activity);
}
