package com.arvex.samdrop;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.arvex.samdrop.airdrop.Prompts;
import com.arvex.samdrop.service.Engine;
import com.arvex.samdrop.service.ReceiverService;
import com.arvex.samdrop.store.TransferStore;
import com.arvex.samdrop.ui.Styles;
import com.arvex.samdrop.util.Logs;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * One screen: is the receiver up, who is it pretending to be, and what has arrived.
 * Everything is built in code — the app deliberately has no dependencies beyond the framework.
 */
public final class MainActivity extends Activity implements Engine.Listener, Prompts.Listener, Logs.Listener {

    private Engine engine;
    private TextView statusText;
    private TextView statusDetail;
    private TextView advertisedText;
    private TextView errorText;
    private TextView webUrlText;
    private TextView consoleText;
    private TextView emptyText;
    private LinearLayout fileList;
    private Switch mainSwitch;
    private Switch webSwitch;
    private EditText nameField;
    private EditText modelField;
    private AlertDialog promptDialog;
    private long shownPromptId = -1;

    private final SimpleDateFormat timeFormat = new SimpleDateFormat("d MMM · HH:mm", Locale.US);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = Engine.get();
        setContentView(buildUi());
        maybeRequestNotifications();

        if (!engine.isRunning() && Prefs.autostart(this)) {
            startService(new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_START));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        engine.addListener(this);
        Prompts.addListener(this);
        Logs.addListener(this);
        refresh();
        Prompts.Pending pending = Prompts.current();
        if (pending != null) showPrompt(pending);
    }

    @Override
    protected void onDestroy() {
        dismissPrompt();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        engine.removeListener(this);
        Prompts.removeListener(this);
        Logs.removeListener(this);
        super.onPause();
    }

    // --------------------------------------------------------------------- UI

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackground(Styles.background(this));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = Styles.dp(this, 20);
        column.setPadding(pad, pad + Styles.dp(this, 18), pad, pad + Styles.dp(this, 28));
        scroll.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = Styles.text(this, "SamDrop", 34, Styles.WHITE, true);
        column.addView(title);
        TextView subtitle = Styles.text(this,
                "AirDrop receiver · announces itself as an iPhone", 14, Styles.GRAY, false);
        column.addView(subtitle);
        column.addView(Styles.spacer(this, 18));

        column.addView(buildStatusCard());
        column.addView(buildIdentityCard());
        column.addView(buildReceivedCard());
        column.addView(buildFallbackCard());
        column.addView(buildConsoleCard());

        TextView footer = Styles.text(this,
                "Discovery uses Bonjour (_airdrop._tcp). Keep both devices on the same Wi-Fi network.",
                12, Styles.GRAY, false);
        footer.setPadding(0, Styles.dp(this, 4), 0, 0);
        column.addView(footer);

        root.addView(scroll);
        return root;
    }

    private View buildStatusCard() {
        LinearLayout card = Styles.card(this);

        LinearLayout row = Styles.row(this);
        row.addView(Styles.dot(this, Styles.RED, 10));
        TextView label = Styles.text(this, "Receiving off", 20, Styles.WHITE, true);
        label.setPadding(Styles.dp(this, 10), 0, 0, 0);
        row.addView(label);
        statusText = label;
        row.addView(Styles.flexibleSpace(this));

        mainSwitch = new Switch(this);
        mainSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) {
                startService(new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_START));
            } else {
                startService(new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_STOP));
            }
        });
        row.addView(mainSwitch);
        card.addView(row);

        statusDetail = Styles.text(this, "Starting…", 13, Styles.GRAY, false);
        statusDetail.setPadding(0, Styles.dp(this, 8), 0, 0);
        card.addView(statusDetail);

        advertisedText = Styles.text(this, "", 13, Styles.GRAY, false);
        advertisedText.setPadding(0, Styles.dp(this, 4), 0, 0);
        card.addView(advertisedText);

        errorText = Styles.text(this, "", 13, Styles.RED, false);
        errorText.setPadding(0, Styles.dp(this, 6), 0, 0);
        errorText.setVisibility(View.GONE);
        card.addView(errorText);
        return card;
    }

    private View buildIdentityCard() {
        LinearLayout card = Styles.card(this);
        card.addView(Styles.text(this, "Identity", 17, Styles.WHITE, true));
        TextView hint = Styles.text(this,
                "The name and model string the other device sees.", 12, Styles.GRAY, false);
        hint.setPadding(0, Styles.dp(this, 4), 0, Styles.dp(this, 12));
        card.addView(hint);

        LinearLayout fields = Styles.row(this);
        nameField = field(Prefs.displayName(this), "Name");
        modelField = field(Prefs.modelName(this), "Model (iPhone16,1)");
        LinearLayout.LayoutParams fieldParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fieldParams.rightMargin = Styles.dp(this, 8);
        fields.addView(nameField, fieldParams);
        fields.addView(modelField, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(fields);

        Button apply = new Button(this);
        apply.setText("Apply");
        apply.setAllCaps(false);
        apply.setTextColor(Styles.WHITE);
        apply.setBackground(Styles.rounded(Styles.BLUE, 14, this));
        apply.setOnClickListener(v -> {
            String name = nameField.getText().toString().trim();
            String model = modelField.getText().toString().trim();
            if (TextUtils.isEmpty(name)) name = Prefs.DEFAULT_NAME;
            if (TextUtils.isEmpty(model)) model = Prefs.DEFAULT_MODEL;
            engine.updateIdentity(name, model);
            Toast.makeText(this, "Advertised as " + name, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams applyParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        applyParams.topMargin = Styles.dp(this, 12);
        card.addView(apply, applyParams);
        return card;
    }

    private EditText field(String value, String hint) {
        EditText edit = new EditText(this);
        edit.setText(value);
        edit.setHint(hint);
        edit.setSingleLine(true);
        edit.setTextSize(14);
        edit.setTextColor(Styles.WHITE);
        edit.setHintTextColor(Styles.GRAY);
        edit.setInputType(InputType.TYPE_CLASS_TEXT);
        edit.setBackground(Styles.roundedStroke(Styles.CARD, Styles.CARD_STROKE, 12, this));
        int p = Styles.dp(this, 10);
        edit.setPadding(p, p, p, p);
        return edit;
    }

    private View buildReceivedCard() {
        LinearLayout card = Styles.card(this);
        LinearLayout header = Styles.row(this);
        header.addView(Styles.text(this, "Received", 17, Styles.WHITE, true));
        header.addView(Styles.flexibleSpace(this));
        TextView clear = Styles.text(this, "Clear", 14, Styles.BLUE, true);
        clear.setPadding(Styles.dp(this, 10), Styles.dp(this, 4), 0, Styles.dp(this, 4));
        clear.setOnClickListener(v -> engine.clearTransfers());
        header.addView(clear);
        card.addView(header);

        emptyText = Styles.text(this, "Nothing yet. Files you receive appear here.",
                13, Styles.GRAY, false);
        emptyText.setPadding(0, Styles.dp(this, 10), 0, 0);
        card.addView(emptyText);

        fileList = new LinearLayout(this);
        fileList.setOrientation(LinearLayout.VERTICAL);
        fileList.setPadding(0, Styles.dp(this, 6), 0, 0);
        card.addView(fileList);
        return card;
    }

    private View buildFallbackCard() {
        LinearLayout card = Styles.card(this);
        LinearLayout header = Styles.row(this);
        header.addView(Styles.text(this, "Browser fallback", 17, Styles.WHITE, true));
        header.addView(Styles.flexibleSpace(this));
        webSwitch = new Switch(this);
        webSwitch.setChecked(Prefs.webFallback(this));
        webSwitch.setOnCheckedChangeListener((b, checked) -> engine.setWebEnabled(checked));
        header.addView(webSwitch);
        card.addView(header);

        TextView hint = Styles.text(this,
                "No discovery? Open this address in Safari on the iPhone and push files over Wi-Fi.",
                12, Styles.GRAY, false);
        hint.setPadding(0, Styles.dp(this, 6), 0, Styles.dp(this, 10));
        card.addView(hint);

        webUrlText = Styles.text(this, "—", 16, Styles.BLUE, true);
        webUrlText.setTextIsSelectable(true);
        card.addView(webUrlText);
        return card;
    }

    private View buildConsoleCard() {
        LinearLayout card = Styles.card(this);
        LinearLayout header = Styles.row(this);
        header.addView(Styles.text(this, "Console", 17, Styles.WHITE, true));
        header.addView(Styles.flexibleSpace(this));
        TextView hide = Styles.text(this, "hide", 13, Styles.BLUE, true);
        header.addView(hide);
        card.addView(header);

        consoleText = Styles.mono(this, "", 10.5f, Styles.GRAY);
        consoleText.setPadding(0, Styles.dp(this, 8), 0, 0);
        consoleText.setMaxLines(400);
        consoleText.setTextIsSelectable(true);
        final View consoleView = consoleText;
        hide.setOnClickListener(v -> {
            boolean visible = consoleView.getVisibility() == View.VISIBLE;
            consoleView.setVisibility(visible ? View.GONE : View.VISIBLE);
            hide.setText(visible ? "show" : "hide");
        });
        card.addView(consoleText);
        return card;
    }

    // ---------------------------------------------------------------- rendering

    private void refresh() {
        boolean running = engine.isRunning();
        mainSwitch.setOnCheckedChangeListener(null);
        mainSwitch.setChecked(running);
        mainSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) {
                startService(new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_START));
            } else {
                startService(new Intent(this, ReceiverService.class).setAction(ReceiverService.ACTION_STOP));
            }
        });

        statusText.setText(running ? "Discoverable" : "Receiving off");
        statusText.setTextColor(running ? Styles.GREEN : Styles.WHITE);

        StringBuilder detail = new StringBuilder();
        detail.append("Model ").append(engine.identity().modelName);
        if (running && engine.port() > 0) detail.append(" · TLS port ").append(engine.port());
        String ip = Engine.localIpv4();
        if (ip != null && running) detail.append(" · ").append(ip);
        statusDetail.setText(detail.toString());

        advertisedText.setText(running
                ? "Announced as “" + engine.identity().displayName + "” · _airdrop._tcp"
                : "Start the receiver to announce an AirDrop endpoint.");

        String error = engine.error();
        if (error != null && !error.isEmpty()) {
            errorText.setText("Error: " + error);
            errorText.setVisibility(View.VISIBLE);
        } else {
            errorText.setVisibility(View.GONE);
        }

        renderTransfers();

        String url = engine.isWebRunning() ? engine.webUrl() : null;
        webUrlText.setText(url == null ? "Not running" : url);
        webUrlText.setTextColor(url == null ? Styles.GRAY : Styles.BLUE);
        webSwitch.setOnCheckedChangeListener(null);
        webSwitch.setChecked(Prefs.webFallback(this));
        webSwitch.setOnCheckedChangeListener((b, checked) -> engine.setWebEnabled(checked));

        renderConsole();
    }

    private void renderTransfers() {
        List<TransferStore.Transfer> transfers = engine.transfers();
        fileList.removeAllViews();
        boolean empty = transfers.isEmpty();
        emptyText.setVisibility(empty ? View.VISIBLE : View.GONE);
        if (empty) return;

        for (TransferStore.Transfer t : transfers) {
            LinearLayout row = Styles.row(this);
            row.setBackground(Styles.rounded(Styles.CARD, 14, this));
            int p = Styles.dp(this, 10);
            row.setPadding(p, p, p, p);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.bottomMargin = Styles.dp(this, 8);
            row.setLayoutParams(rowParams);

            TextView badge = Styles.text(this, icon(t.name), 10, Styles.WHITE, true);
            badge.setBackground(Styles.rounded(Styles.BLUE, 10, this));
            badge.setGravity(Gravity.CENTER);
            int size = Styles.dp(this, 38);
            badge.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            row.addView(badge);

            LinearLayout text = new LinearLayout(this);
            text.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textParams.leftMargin = Styles.dp(this, 12);
            text.setLayoutParams(textParams);
            TextView name = Styles.text(this, t.name, 14, Styles.WHITE, true);
            name.setMaxLines(1);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            text.addView(name);
            String meta = TransferStore.humanSize(t.size) + " · " + timeFormat.format(new Date(t.time))
                    + (t.source != null && !t.source.isEmpty() ? " · " + t.source : "");
            text.addView(Styles.text(this, meta, 11, Styles.GRAY, false));
            row.addView(text);

            row.setOnClickListener(v -> open(t));
            fileList.addView(row);
        }
    }

    private static String icon(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".heic") || lower.endsWith(".gif")) return "IMG";
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".mkv")) return "VID";
        if (lower.endsWith(".pdf")) return "PDF";
        if (lower.endsWith(".txt") || lower.endsWith(".md")) return "TXT";
        if (lower.endsWith(".zip") || lower.endsWith(".gz")) return "ZIP";
        return "FILE";
    }

    private void open(TransferStore.Transfer t) {
        if (t.uri == null || t.uri.startsWith("file://")) {
            Toast.makeText(this, "Saved in Download/SamDrop/" + t.name, Toast.LENGTH_LONG).show();
            return;
        }
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(Uri.parse(t.uri), TransferStore.guessMime(t.name));
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(view);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No app can open " + t.name, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Toast.makeText(this, "Could not open: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void renderConsole() {
        List<String> lines = Logs.snapshot();
        int from = Math.max(0, lines.size() - 80);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.size(); i++) {
            sb.append(lines.get(i)).append('\n');
        }
        String value = sb.toString();
        if (!value.equals(consoleText.getText().toString())) {
            consoleText.setText(value);
        }
    }

    // ------------------------------------------------------------------ prompts

    private void showPrompt(Prompts.Pending pending) {
        if (pending == null || pending.id == shownPromptId) return;
        shownPromptId = pending.id;
        StringBuilder message = new StringBuilder();
        message.append(pending.senderName);
        if (!TextUtils.isEmpty(pending.senderModel)) message.append(" (").append(pending.senderModel).append(")");
        message.append(" wants to send you ");
        if (pending.fileNames.isEmpty()) {
            message.append("a file.");
        } else {
            message.append(pending.fileNames.size() == 1 ? "one file:" : pending.fileNames.size() + " files:");
            for (String n : pending.fileNames) {
                message.append("\n• ").append(n);
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("Incoming AirDrop")
                .setMessage(message.toString())
                .setPositiveButton("Accept", (d, w) -> engine.answerPrompt(pending.id, true))
                .setNegativeButton("Decline", (d, w) -> engine.answerPrompt(pending.id, false))
                .setOnDismissListener(d -> shownPromptId = -1);
        promptDialog = builder.create();
        promptDialog.setCanceledOnTouchOutside(false);
        promptDialog.show();
        if (promptDialog.getWindow() != null) {
            promptDialog.getWindow().setBackgroundDrawable(Styles.roundedStroke(
                    android.graphics.Color.parseColor("#1B2230"), Styles.CARD_STROKE, 20, this));
        }
    }

    private void dismissPrompt() {
        if (promptDialog != null) {
            promptDialog.dismiss();
            promptDialog = null;
        }
        shownPromptId = -1;
    }

    private void maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 42);
        }
    }

    // ------------------------------------------------------------------ callbacks

    @Override
    public void onStateChanged() {
        runOnUiThread(this::refresh);
    }

    @Override
    public void onTransfersReceived(List<TransferStore.Transfer> transfers) {
        runOnUiThread(() -> {
            refresh();
            if (!transfers.isEmpty()) {
                Toast.makeText(this, "Received " + transfers.get(0).name, Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    public void onPromptChanged(Prompts.Pending pending) {
        runOnUiThread(() -> {
            if (pending == null) {
                dismissPrompt();
            } else {
                showPrompt(pending);
            }
        });
    }

    @Override
    public void onPromptRequested(Prompts.Pending pending) {
        runOnUiThread(() -> showPrompt(pending));
    }

    @Override
    public void onPromptResolved(Prompts.Pending pending) {
        runOnUiThread(this::dismissPrompt);
    }

    @Override
    public void onLog(String line) {
        runOnUiThread(this::renderConsole);
    }
}
