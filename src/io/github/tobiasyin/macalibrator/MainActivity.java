package io.github.tobiasyin.macalibrator;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Music Assistant Multi-Protocol Speaker Acoustic Calibrator.
 *
 * Drives stock Music Assistant 2.11+'s built-in Sendspin calibration chirp stream
 * (1.000 s periodic 500-8000 Hz log sweep), measures each speaker's relative
 * acoustic arrival offset via matched-filter Hilbert envelope correlation, and
 * writes calibrated delays back to BOTH native Sendspin (`sendspin_static_delay`)
 * AND bridged AirPlay / Squeezelite (`sync_adjust`) players.
 */
public final class MainActivity extends Activity implements AudioCaptureEngine.Listener {
    private static final String PREFS_NAME = "ma_calibrator_prefs";
    private static final String KEY_URL = "server_url";
    private static final String KEY_TOKEN = "auth_token";
    private static final String KEY_USER = "username";
    private static final String DEFAULT_URL = "http://homeassistant.local:8095";

    private static final int REQ_RECORD_AUDIO = 1001;
    private static final long KEEP_ALIVE_INTERVAL_MS = 45_000L;
    private static final int SETTLING_SECONDS = 3;

    // Dark studio theme colors
    private static final int C_BG = Color.parseColor("#0F1218");
    private static final int C_CARD = Color.parseColor("#181D27");
    private static final int C_CARD_ACTIVE = Color.parseColor("#172536");
    private static final int C_BORDER = Color.parseColor("#263042");
    private static final int C_PRIMARY = Color.parseColor("#38BDF8");
    private static final int C_PRIMARY_DARK = Color.parseColor("#0284C7");
    private static final int C_SUCCESS = Color.parseColor("#22C55E");
    private static final int C_WARN = Color.parseColor("#F59E0B");
    private static final int C_DANGER = Color.parseColor("#EF4444");
    private static final int C_TEXT = Color.parseColor("#F1F5F9");
    private static final int C_MUTED = Color.parseColor("#94A3B8");
    private static final int C_INPUT_BG = Color.parseColor("#0B0F17");

    private enum Screen { LOGIN, SELECT, MEASURE, REVIEW }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();

    private SharedPreferences prefs;
    private MaApiClient api;
    private AudioCaptureEngine audioEngine;

    private Screen currentScreen = Screen.LOGIN;
    private LinearLayout rootContainer;
    private String loggedInUser = "";

    private List<MaApiClient.EligiblePlayer> eligiblePlayers = new ArrayList<>();
    private final Set<String> selectedIds = new LinkedHashSet<>();
    private int chirpCount = 20;
    private boolean forceTakeover = true;
    private MaApiClient.SessionState orphanSession = null;

    private final List<MaApiClient.EligiblePlayer> sessionPlayers = new ArrayList<>();
    private final Map<String, List<DelayMath.ChirpSample>> measurements = new LinkedHashMap<>();
    private String soloedPlayerId = null;
    private boolean sessionActive = false;
    private boolean busyRequest = false;
    private String lastApplyLog = null;

    private WaveformView waveformView;
    private TextView tvLiveMetrics;
    private TextView tvLivePrompt;
    private ProgressBar progressChirp;
    private LinearLayout speakerMeasureList;
    private Button btnGoReview;

    private DelayMath.CalibrationSolution currentSolution;

    private final Runnable keepAliveTask = new Runnable() {
        @Override
        public void run() {
            if (!sessionActive) return;
            netExec.execute(() -> {
                try {
                    api.keepAlive();
                } catch (Exception e) {
                    ui.post(() -> {
                        if (sessionActive) {
                            toast(getString(R.string.toast_keepalive_failed, e.getMessage()));
                        }
                    });
                }
            });
            ui.postDelayed(this, KEEP_ALIVE_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        api = new MaApiClient(
                prefs.getString(KEY_URL, DEFAULT_URL),
                prefs.getString(KEY_TOKEN, "")
        );
        audioEngine = new AudioCaptureEngine(this, this);

        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_BG);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(C_BG);
        scroll.setFillViewport(true);

        rootContainer = new LinearLayout(this);
        rootContainer.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        rootContainer.setPadding(pad, pad, pad, pad * 2);
        scroll.addView(rootContainer, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            rootContainer.setPadding(pad, top + dp(12), pad, bottom + dp(24));
            return insets;
        });

        setContentView(scroll);

        if (!api.getToken().isEmpty()) {
            verifySavedTokenAndLoad();
        } else {
            renderLoginScreen(getString(R.string.login_prompt));
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(keepAliveTask);
        audioEngine.stopSessionCapture();
        if (sessionActive) {
            sessionActive = false;
            final MaApiClient client = api;
            new Thread(() -> {
                try {
                    client.stopSession();
                } catch (Exception ignored) {
                }
            }).start();
        }
        netExec.shutdownNow();
    }

    @Override
    public void onBackPressed() {
        if (currentScreen == Screen.REVIEW) {
            currentScreen = Screen.MEASURE;
            renderMeasureScreen();
            return;
        }
        if (currentScreen == Screen.MEASURE && sessionActive) {
            confirmAbortSession();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startCalibrationSession();
            } else {
                toast(getString(R.string.toast_need_mic));
            }
        }
    }

    // ==================== Auth & Bootstrap ====================

    private void verifySavedTokenAndLoad() {
        renderLoading(getString(R.string.login_connecting));
        netExec.execute(() -> {
            try {
                String user = api.verifyAuth();
                List<MaApiClient.EligiblePlayer> players = api.getEligiblePlayersEnriched();
                MaApiClient.SessionState existing = api.getSession();
                ui.post(() -> {
                    loggedInUser = user;
                    eligiblePlayers = players;
                    orphanSession = existing;
                    preselectEligiblePlayers();
                    currentScreen = Screen.SELECT;
                    renderSelectScreen();
                });
            } catch (Exception e) {
                ui.post(() -> renderLoginScreen(getString(R.string.login_expired, e.getMessage())));
            }
        });
    }

    private void preselectEligiblePlayers() {
        selectedIds.clear();
        for (MaApiClient.EligiblePlayer p : eligiblePlayers) {
            if (!p.silent) {
                selectedIds.add(p.playerId);
            }
        }
    }

    // ==================== Screen 1: Login ====================

    private void renderLoginScreen(String message) {
        currentScreen = Screen.LOGIN;
        setKeepScreenOn(false);
        rootContainer.removeAllViews();

        addHeader(getString(R.string.app_name), getString(R.string.app_subtitle));

        LinearLayout card = makeCard(false);
        if (message != null && !message.isEmpty()) {
            TextView tvMsg = makeText(message, 13, C_WARN, false);
            tvMsg.setPadding(0, 0, 0, dp(10));
            card.addView(tvMsg);
        }

        card.addView(makeLabel(getString(R.string.login_server_url)));
        EditText etUrl = makeInput(api.getBaseUrl(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etUrl.setHint(R.string.login_server_hint);
        card.addView(etUrl);

        card.addView(makeLabel(getString(R.string.login_username)));
        EditText etUser = makeInput(prefs.getString(KEY_USER, ""), InputType.TYPE_CLASS_TEXT);
        etUser.setHint(R.string.login_username_hint);
        card.addView(etUser);

        card.addView(makeLabel(getString(R.string.login_password)));
        EditText etPass = makeInput("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etPass.setHint(R.string.login_password_hint);
        card.addView(etPass);

        Button btnLogin = makeButton(getString(R.string.login_btn_password), C_PRIMARY_DARK, C_TEXT);
        btnLogin.setOnClickListener(v -> {
            String url = etUrl.getText().toString().trim();
            String user = etUser.getText().toString().trim();
            String pass = etPass.getText().toString();
            if (url.isEmpty() || user.isEmpty() || pass.isEmpty()) {
                toast(getString(R.string.login_fill_creds));
                return;
            }
            api.setBaseUrl(url);
            renderLoading(getString(R.string.login_signing_in));
            netExec.execute(() -> {
                try {
                    String tok = api.login(user, pass);
                    prefs.edit()
                            .putString(KEY_URL, api.getBaseUrl())
                            .putString(KEY_TOKEN, tok)
                            .putString(KEY_USER, user)
                            .apply();
                    String me = api.verifyAuth();
                    List<MaApiClient.EligiblePlayer> players = api.getEligiblePlayersEnriched();
                    MaApiClient.SessionState existing = api.getSession();
                    ui.post(() -> {
                        loggedInUser = me;
                        eligiblePlayers = players;
                        orphanSession = existing;
                        preselectEligiblePlayers();
                        currentScreen = Screen.SELECT;
                        renderSelectScreen();
                    });
                } catch (Exception e) {
                    ui.post(() -> renderLoginScreen(getString(R.string.login_failed, e.getMessage())));
                }
            });
        });
        card.addView(btnLogin, marginTop(dp(14)));

        View div = new View(this);
        div.setBackgroundColor(C_BORDER);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dlp.setMargins(0, dp(18), 0, dp(14));
        card.addView(div, dlp);

        card.addView(makeLabel(getString(R.string.login_token_label)));
        EditText etToken = makeInput("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etToken.setHint(R.string.login_token_hint);
        card.addView(etToken);

        Button btnToken = makeButton(getString(R.string.login_btn_token), C_BORDER, C_TEXT);
        btnToken.setOnClickListener(v -> {
            String url = etUrl.getText().toString().trim();
            String tok = etToken.getText().toString().trim();
            if (url.isEmpty() || tok.isEmpty()) {
                toast(getString(R.string.login_fill_token));
                return;
            }
            api.setBaseUrl(url);
            api.setToken(tok);
            prefs.edit().putString(KEY_URL, api.getBaseUrl()).putString(KEY_TOKEN, tok).apply();
            verifySavedTokenAndLoad();
        });
        card.addView(btnToken, marginTop(dp(10)));

        rootContainer.addView(card);

        LinearLayout infoCard = makeCard(false);
        infoCard.addView(makeText(getString(R.string.how_it_works_title), 14, C_PRIMARY, true));
        infoCard.addView(makeText(getString(R.string.how_it_works_body), 12.5f, C_MUTED, false),
                marginTop(dp(6)));
        rootContainer.addView(infoCard, marginTop(dp(12)));
    }

    // ==================== Screen 2: Select Speakers ====================

    private void renderSelectScreen() {
        currentScreen = Screen.SELECT;
        setKeepScreenOn(false);
        rootContainer.removeAllViews();

        addHeader(getString(R.string.select_title), api.getBaseUrl() + " · " + loggedInUser);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnRefresh = makeSmallButton(getString(R.string.btn_refresh), C_CARD);
        btnRefresh.setOnClickListener(v -> refreshEligiblePlayers());
        Button btnLogout = makeSmallButton(getString(R.string.btn_switch_account), C_CARD);
        btnLogout.setOnClickListener(v -> {
            prefs.edit().remove(KEY_TOKEN).apply();
            api.setToken("");
            renderLoginScreen(getString(R.string.login_signed_out));
        });
        topRow.addView(btnRefresh, weightParams(1, dp(6)));
        topRow.addView(btnLogout, weightParams(1, 0));
        rootContainer.addView(topRow, marginTop(dp(4)));

        if (lastApplyLog != null && !lastApplyLog.isEmpty()) {
            LinearLayout logCard = makeCard(true);
            logCard.addView(makeText(getString(R.string.last_apply_title), 14, C_SUCCESS, true));
            logCard.addView(makeText(lastApplyLog, 12.5f, C_TEXT, false), marginTop(dp(6)));
            rootContainer.addView(logCard, marginTop(dp(12)));
        }

        if (orphanSession != null) {
            LinearLayout warnCard = makeCard(false);
            warnCard.setBackground(makeRoundedBg(Color.parseColor("#2B1D12"), C_WARN, dp(12)));
            warnCard.addView(makeText(getString(R.string.orphan_title), 14, C_WARN, true));
            warnCard.addView(makeText(getString(R.string.orphan_desc, orphanSession.playerIds.size()),
                    12.5f, C_TEXT, false), marginTop(dp(4)));
            Button btnStopOrphan = makeButton(getString(R.string.orphan_stop_btn), C_DANGER, C_TEXT);
            btnStopOrphan.setOnClickListener(v -> {
                renderLoading(getString(R.string.orphan_stopping));
                netExec.execute(() -> {
                    try {
                        api.stopSession();
                        List<MaApiClient.EligiblePlayer> players = api.getEligiblePlayersEnriched();
                        MaApiClient.SessionState st = api.getSession();
                        ui.post(() -> {
                            eligiblePlayers = players;
                            orphanSession = st;
                            preselectEligiblePlayers();
                            toast(getString(R.string.orphan_stopped));
                            renderSelectScreen();
                        });
                    } catch (Exception e) {
                        ui.post(() -> {
                            toast(getString(R.string.orphan_stop_failed, e.getMessage()));
                            renderSelectScreen();
                        });
                    }
                });
            });
            warnCard.addView(btnStopOrphan, marginTop(dp(10)));
            rootContainer.addView(warnCard, marginTop(dp(12)));
        }

        LinearLayout listCard = makeCard(false);
        listCard.addView(makeText(getString(R.string.online_speakers_title, eligiblePlayers.size()),
                15, C_TEXT, true));
        listCard.addView(makeText(getString(R.string.online_speakers_hint), 12, C_MUTED, false),
                marginTop(dp(2)));

        if (eligiblePlayers.isEmpty()) {
            listCard.addView(makeText(getString(R.string.no_speakers_found), 13, C_WARN, false),
                    marginTop(dp(10)));
        } else {
            for (MaApiClient.EligiblePlayer p : eligiblePlayers) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(4), dp(10), dp(4), dp(10));

                CheckBox cb = new CheckBox(this);
                cb.setChecked(selectedIds.contains(p.playerId));
                cb.setEnabled(!p.silent);
                cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (isChecked) selectedIds.add(p.playerId);
                    else selectedIds.remove(p.playerId);
                });
                row.addView(cb);

                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);
                info.setPadding(dp(6), 0, 0, 0);

                TextView tvName = makeText(p.name, 15, p.silent ? C_MUTED : C_TEXT, true);
                info.addView(tvName);

                String delayLabel;
                if (p.delayKind == DelayMath.DelayKind.SENDSPIN_STATIC_DELAY) {
                    delayLabel = getString(R.string.delay_label_static, p.currentDelayMs);
                } else if (p.delayKind == DelayMath.DelayKind.SYNC_ADJUST) {
                    delayLabel = getString(R.string.delay_label_sync_adjust, formatSignedMs(p.currentDelayMs));
                } else {
                    delayLabel = getString(R.string.delay_label_manual);
                }
                StringBuilder sub = new StringBuilder();
                sub.append("[").append(p.protocolBadge).append("] ").append(delayLabel);
                if (p.silent) sub.append(getString(R.string.badge_silent));
                if (p.busy) sub.append(getString(R.string.badge_busy));
                TextView tvSub = makeText(sub.toString(), 12,
                        p.silent ? C_DANGER : (p.busy ? C_WARN : C_MUTED), false);
                info.addView(tvSub);

                row.addView(info, weightParams(1, 0));
                row.setOnClickListener(v -> {
                    if (!p.silent) cb.toggle();
                    else toast(getString(R.string.toast_unmute_first, p.name));
                });
                listCard.addView(row);

                View sep = new View(this);
                sep.setBackgroundColor(C_BORDER);
                listCard.addView(sep, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
        }
        rootContainer.addView(listCard, marginTop(dp(12)));

        LinearLayout optCard = makeCard(false);
        optCard.addView(makeText(getString(R.string.options_title), 14, C_TEXT, true));

        LinearLayout countRow = new LinearLayout(this);
        countRow.setOrientation(LinearLayout.HORIZONTAL);
        countRow.setGravity(Gravity.CENTER_VERTICAL);
        countRow.addView(makeText(getString(R.string.chirps_per_speaker), 13, C_MUTED, false),
                weightParams(1, 0));
        for (int cnt : new int[]{10, 20, 30}) {
            Button b = makeSmallButton(getString(R.string.chirps_option, cnt),
                    (chirpCount == cnt) ? C_PRIMARY_DARK : C_INPUT_BG);
            b.setOnClickListener(v -> {
                chirpCount = cnt;
                renderSelectScreen();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
            lp.leftMargin = dp(6);
            countRow.addView(b, lp);
        }
        optCard.addView(countRow, marginTop(dp(8)));

        LinearLayout forceRow = new LinearLayout(this);
        forceRow.setOrientation(LinearLayout.HORIZONTAL);
        forceRow.setGravity(Gravity.CENTER_VERTICAL);
        forceRow.addView(makeText(getString(R.string.force_takeover_label), 12.5f, C_MUTED, false),
                weightParams(1, 0));
        Switch swForce = new Switch(this);
        swForce.setChecked(forceTakeover);
        swForce.setOnCheckedChangeListener((btn, checked) -> forceTakeover = checked);
        forceRow.addView(swForce);
        optCard.addView(forceRow, marginTop(dp(10)));
        rootContainer.addView(optCard, marginTop(dp(12)));

        Button btnStart = makeButton(getString(R.string.btn_start_session), C_PRIMARY_DARK, C_TEXT);
        btnStart.setOnClickListener(v -> {
            if (selectedIds.size() < 2) {
                toast(getString(R.string.toast_select_two));
                return;
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
                return;
            }
            startCalibrationSession();
        });
        rootContainer.addView(btnStart, marginTop(dp(16)));
    }

    private void refreshEligiblePlayers() {
        renderLoading(getString(R.string.loading_refreshing));
        netExec.execute(() -> {
            try {
                List<MaApiClient.EligiblePlayer> players = api.getEligiblePlayersEnriched();
                MaApiClient.SessionState existing = api.getSession();
                ui.post(() -> {
                    eligiblePlayers = players;
                    orphanSession = existing;
                    preselectEligiblePlayers();
                    renderSelectScreen();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    toast(getString(R.string.toast_refresh_failed, e.getMessage()));
                    renderSelectScreen();
                });
            }
        });
    }

    // ==================== Session Lifecycle ====================

    private void startCalibrationSession() {
        sessionPlayers.clear();
        measurements.clear();
        soloedPlayerId = null;
        lastApplyLog = null;
        List<String> ids = new ArrayList<>();
        for (MaApiClient.EligiblePlayer p : eligiblePlayers) {
            if (selectedIds.contains(p.playerId)) {
                sessionPlayers.add(p);
                ids.add(p.playerId);
            }
        }

        renderLoading(getString(R.string.loading_starting));
        netExec.execute(() -> {
            try {
                api.startSession(ids, forceTakeover);
                ui.post(() -> {
                    sessionActive = true;
                    setKeepScreenOn(true);
                    audioEngine.startSessionCapture();
                    ui.removeCallbacks(keepAliveTask);
                    ui.postDelayed(keepAliveTask, KEEP_ALIVE_INTERVAL_MS);
                    currentScreen = Screen.MEASURE;
                    renderMeasureScreen();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    toast(getString(R.string.toast_start_failed, e.getMessage()));
                    renderSelectScreen();
                });
            }
        });
    }

    private void confirmAbortSession() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.abort_dialog_title)
                .setMessage(R.string.abort_dialog_msg)
                .setPositiveButton(R.string.abort_dialog_confirm, (d, w) -> abortSessionAndReturn())
                .setNegativeButton(R.string.abort_dialog_cancel, null)
                .show();
    }

    private void abortSessionAndReturn() {
        ui.removeCallbacks(keepAliveTask);
        audioEngine.stopSessionCapture();
        sessionActive = false;
        soloedPlayerId = null;
        setKeepScreenOn(false);
        renderLoading(getString(R.string.orphan_stopping));
        netExec.execute(() -> {
            try {
                api.stopSession();
                List<MaApiClient.EligiblePlayer> players = api.getEligiblePlayersEnriched();
                ui.post(() -> {
                    eligiblePlayers = players;
                    orphanSession = null;
                    toast(getString(R.string.abort_done));
                    renderSelectScreen();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    toast(getString(R.string.orphan_stop_failed, e.getMessage()));
                    renderSelectScreen();
                });
            }
        });
    }

    // ==================== Screen 3: Walk & Measure ====================

    private void renderMeasureScreen() {
        currentScreen = Screen.MEASURE;
        rootContainer.removeAllViews();

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(makeText(getString(R.string.measure_title), 20, C_TEXT, true));
        titleCol.addView(makeText(getString(R.string.session_locked_banner), 12, C_SUCCESS, false));
        topBar.addView(titleCol, weightParams(1, dp(8)));

        Button btnAbort = makeSmallButton(getString(R.string.btn_abort), C_DANGER);
        btnAbort.setOnClickListener(v -> confirmAbortSession());
        topBar.addView(btnAbort);
        rootContainer.addView(topBar);

        LinearLayout scopeCard = makeCard(false);
        waveformView = new WaveformView(this);
        scopeCard.addView(waveformView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(125)));

        tvLiveMetrics = makeText(getString(R.string.live_metrics_init), 12, C_MUTED, false);
        scopeCard.addView(tvLiveMetrics, marginTop(dp(8)));

        tvLivePrompt = makeText(getString(R.string.live_prompt_idle), 13.5f, C_PRIMARY, true);
        scopeCard.addView(tvLivePrompt, marginTop(dp(4)));

        progressChirp = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressChirp.setMax(chirpCount);
        progressChirp.setProgress(0);
        scopeCard.addView(progressChirp, marginTop(dp(8)));

        rootContainer.addView(scopeCard, marginTop(dp(12)));

        speakerMeasureList = new LinearLayout(this);
        speakerMeasureList.setOrientation(LinearLayout.VERTICAL);
        rootContainer.addView(speakerMeasureList, marginTop(dp(10)));
        rebuildSpeakerMeasureCards();

        btnGoReview = makeButton("", C_SUCCESS, Color.parseColor("#052E16"));
        btnGoReview.setOnClickListener(v -> openReviewScreen());
        rootContainer.addView(btnGoReview, marginTop(dp(14)));
        updateReviewButtonState();
    }

    private void rebuildSpeakerMeasureCards() {
        if (speakerMeasureList == null) return;
        speakerMeasureList.removeAllViews();
        String measuringId = audioEngine.getActivePlayerId();

        for (MaApiClient.EligiblePlayer p : sessionPlayers) {
            boolean isMeasuring = p.playerId.equals(measuringId);
            boolean isSolo = p.playerId.equals(soloedPlayerId);
            List<DelayMath.ChirpSample> samples = measurements.get(p.playerId);
            boolean done = (samples != null && !samples.isEmpty() && !isMeasuring);

            LinearLayout card = makeCard(isMeasuring || done);
            if (isMeasuring) {
                card.setBackground(makeRoundedBg(C_CARD_ACTIVE, C_PRIMARY, dp(12)));
            } else if (done) {
                card.setBackground(makeRoundedBg(C_CARD, C_SUCCESS, dp(12)));
            }

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            left.addView(makeText(p.name + "  [" + p.protocolBadge + "]", 15, C_TEXT, true));

            String statusStr;
            int statusColor;
            if (isMeasuring) {
                statusStr = getString(R.string.speaker_status_measuring, chirpCount);
                statusColor = C_PRIMARY;
            } else if (done) {
                DelayMath.SpeakerStats st = DelayMath.computeSpeakerStats(samples, 0.0);
                statusStr = getString(R.string.speaker_status_done,
                        st.keptCount, st.totalCount, st.stdDevMs, st.medianSnr);
                statusColor = (st.stdDevMs <= 2.5) ? C_SUCCESS : C_WARN;
            } else if (isSolo) {
                statusStr = getString(R.string.speaker_status_solo);
                statusColor = C_WARN;
            } else {
                statusStr = getString(R.string.speaker_status_pending, formatSignedMs(p.currentDelayMs));
                statusColor = C_MUTED;
            }
            left.addView(makeText(statusStr, 12, statusColor, false), marginTop(dp(3)));
            row.addView(left, weightParams(1, dp(8)));

            Button btnAction;
            if (isMeasuring) {
                btnAction = makeSmallButton(getString(R.string.btn_cancel), C_WARN);
                btnAction.setTextColor(Color.parseColor("#1C1917"));
                btnAction.setOnClickListener(v -> {
                    audioEngine.cancelMeasuring();
                    tvLivePrompt.setText(R.string.live_prompt_cancelled);
                    progressChirp.setProgress(0);
                    rebuildSpeakerMeasureCards();
                });
            } else {
                btnAction = makeSmallButton(
                        getString(done ? R.string.btn_remeasure : R.string.btn_measure),
                        done ? C_BORDER : C_PRIMARY_DARK);
                btnAction.setEnabled(!busyRequest && measuringId == null);
                btnAction.setOnClickListener(v -> soloAndMeasureSpeaker(p));
            }
            row.addView(btnAction);

            card.addView(row);
            speakerMeasureList.addView(card, marginTop(dp(8)));
        }
    }

    private void soloAndMeasureSpeaker(MaApiClient.EligiblePlayer player) {
        if (busyRequest) return;
        busyRequest = true;
        audioEngine.cancelMeasuring();
        tvLivePrompt.setText(getString(R.string.live_prompt_switching, player.name));
        progressChirp.setProgress(0);
        rebuildSpeakerMeasureCards();

        netExec.execute(() -> {
            try {
                api.soloPlayer(player.playerId);
                ui.post(() -> {
                    busyRequest = false;
                    soloedPlayerId = player.playerId;
                    measurements.remove(player.playerId);
                    audioEngine.beginMeasuring(player.playerId, chirpCount, SETTLING_SECONDS);
                    tvLivePrompt.setText(getString(R.string.live_prompt_settling_start,
                            player.name, SETTLING_SECONDS));
                    rebuildSpeakerMeasureCards();
                    updateReviewButtonState();
                });
            } catch (Exception e) {
                ui.post(() -> {
                    busyRequest = false;
                    String msg = getString(R.string.live_prompt_solo_failed, e.getMessage());
                    toast(msg);
                    tvLivePrompt.setText(msg);
                    rebuildSpeakerMeasureCards();
                });
            }
        });
    }

    private void updateReviewButtonState() {
        if (btnGoReview == null) return;
        int measured = measurements.size();
        int total = sessionPlayers.size();
        boolean ready = (measured == total && total >= 2 && audioEngine.getActivePlayerId() == null);
        btnGoReview.setText(getString(
                ready ? R.string.btn_review_ready : R.string.btn_review_pending, measured, total));
        btnGoReview.setEnabled(ready);
        btnGoReview.setBackground(makeRoundedBg(ready ? C_SUCCESS : C_BORDER, 0, dp(10)));
        btnGoReview.setTextColor(ready ? Color.parseColor("#052E16") : C_MUTED);
    }

    // ==================== AudioCaptureEngine.Listener ====================

    @Override
    public void onLiveFrame(ChirpDetector.DetectionResult det, int settlingRemaining,
                            int collectedCount, int targetCount, boolean measuring) {
        ui.post(() -> {
            if (currentScreen != Screen.MEASURE || waveformView == null) return;
            String overlay = getString(
                    det.valid ? R.string.waveform_overlay_locked : R.string.waveform_overlay_searching,
                    det.snr);
            waveformView.updateEnvelope(det.previewEnvelope, det.previewPeakBin, det.valid, overlay);

            tvLiveMetrics.setText(getString(R.string.live_metrics_fmt, det.snr, det.rmsDbfs, det.offsetMs));

            if (measuring) {
                String activeId = audioEngine.getActivePlayerId();
                String name = findPlayerName(activeId);
                progressChirp.setMax(targetCount);
                progressChirp.setProgress(collectedCount);
                if (settlingRemaining > 0) {
                    tvLivePrompt.setText(getString(R.string.live_prompt_settling, name, settlingRemaining));
                } else if (det.valid) {
                    tvLivePrompt.setText(getString(R.string.live_prompt_capturing, name, collectedCount, targetCount));
                } else {
                    tvLivePrompt.setText(getString(R.string.live_prompt_low_snr,
                            name, det.snr, collectedCount, targetCount));
                }
            }
        });
    }

    @Override
    public void onChirpCollected(String playerId, DelayMath.ChirpSample sample,
                                 int collectedCount, int targetCount) {
    }

    @Override
    public void onMeasurementCompleted(String playerId, List<DelayMath.ChirpSample> samples) {
        ui.post(() -> {
            measurements.put(playerId, samples);
            vibrateSuccess();
            if (currentScreen == Screen.MEASURE) {
                String name = findPlayerName(playerId);
                DelayMath.SpeakerStats st = DelayMath.computeSpeakerStats(samples, 0.0);
                tvLivePrompt.setText(getString(R.string.live_prompt_done,
                        name, st.keptCount, st.totalCount, st.stdDevMs));
                progressChirp.setProgress(chirpCount);
                rebuildSpeakerMeasureCards();
                updateReviewButtonState();
            }
        });
    }

    @Override
    public void onCaptureError(String message) {
        ui.post(() -> {
            toast(message);
            if (tvLivePrompt != null) {
                tvLivePrompt.setText(getString(R.string.live_prompt_audio_error, message));
            }
        });
    }

    // ==================== Screen 4: Review & Apply ====================

    private void openReviewScreen() {
        List<DelayMath.SpeakerInput> inputs = new ArrayList<>();
        for (MaApiClient.EligiblePlayer p : sessionPlayers) {
            List<DelayMath.ChirpSample> s = measurements.get(p.playerId);
            if (s == null || s.isEmpty()) {
                toast(getString(R.string.toast_unmeasured, p.name));
                return;
            }
            inputs.add(new DelayMath.SpeakerInput(
                    p.playerId,
                    p.name,
                    p.delayKind,
                    p.syncAdjustKey,
                    p.currentDelayMs,
                    s
            ));
        }
        currentSolution = DelayMath.solve(inputs);
        currentScreen = Screen.REVIEW;
        renderReviewScreen();
    }

    private void renderReviewScreen() {
        rootContainer.removeAllViews();
        addHeader(getString(R.string.review_title), getString(R.string.review_subtitle));

        LinearLayout summaryCard = makeCard(false);
        summaryCard.addView(makeText(
                getString(R.string.review_summary_fmt,
                        currentSolution.spreadMs, currentSolution.estimatedClockDriftPpm),
                13.5f, C_PRIMARY, true));
        summaryCard.addView(makeText(getString(R.string.review_sign_hint), 12, C_MUTED, false),
                marginTop(dp(4)));
        rootContainer.addView(summaryCard, marginTop(dp(8)));

        StringBuilder warnings = new StringBuilder();
        for (DelayMath.SpeakerSolution s : currentSolution.speakers) {
            if (s.clamped) {
                if (warnings.length() > 0) warnings.append("\n");
                warnings.append(getString(R.string.warn_clamped, s.name, s.rawTargetConfigMs, s.targetConfigMs));
            }
            if (s.highJitter) {
                if (warnings.length() > 0) warnings.append("\n");
                warnings.append(getString(R.string.warn_high_jitter, s.name, s.stdDevMs));
            }
        }
        if (warnings.length() > 0) {
            LinearLayout warnCard = makeCard(false);
            warnCard.setBackground(makeRoundedBg(Color.parseColor("#2B1D12"), C_WARN, dp(12)));
            warnCard.addView(makeText(getString(R.string.review_warnings_title), 13.5f, C_WARN, true));
            warnCard.addView(makeText(warnings.toString(), 12.5f, C_TEXT, false), marginTop(dp(4)));
            rootContainer.addView(warnCard, marginTop(dp(10)));
        }

        for (DelayMath.SpeakerSolution s : currentSolution.speakers) {
            LinearLayout c = makeCard(false);
            c.addView(makeText(s.name, 16, C_TEXT, true));

            String kindDesc;
            if (s.delayKind == DelayMath.DelayKind.SENDSPIN_STATIC_DELAY) {
                kindDesc = getString(R.string.kind_sendspin);
            } else if (s.delayKind == DelayMath.DelayKind.SYNC_ADJUST) {
                kindDesc = getString(R.string.kind_sync_adjust, s.syncAdjustKey);
            } else {
                kindDesc = getString(R.string.kind_manual);
            }
            c.addView(makeText(kindDesc, 12, C_MUTED, false), marginTop(dp(2)));

            c.addView(makeText(
                    getString(R.string.review_metrics_fmt,
                            s.intrinsicLatencyMs, s.stdDevMs, s.keptCount, s.totalCount, s.medianSnr),
                    12, C_MUTED, false), marginTop(dp(6)));

            String diffText = getString(R.string.review_diff_fmt,
                    formatSignedMs(s.previousConfigMs), formatSignedMs(s.targetConfigMs));
            int diffColor = (s.delayKind == DelayMath.DelayKind.FIXED_MANUAL) ? C_WARN : C_SUCCESS;
            c.addView(makeText(diffText, 15, diffColor, true), marginTop(dp(6)));
            rootContainer.addView(c, marginTop(dp(10)));
        }

        Button btnApply = makeButton(getString(R.string.btn_apply_all), C_SUCCESS, Color.parseColor("#052E16"));
        btnApply.setOnClickListener(v -> applyCalibrationToServer());
        rootContainer.addView(btnApply, marginTop(dp(16)));

        Button btnBack = makeButton(getString(R.string.btn_back_measure), C_CARD, C_TEXT);
        btnBack.setOnClickListener(v -> {
            currentScreen = Screen.MEASURE;
            renderMeasureScreen();
        });
        rootContainer.addView(btnBack, marginTop(dp(10)));
    }

    private void applyCalibrationToServer() {
        if (currentSolution == null) return;
        ui.removeCallbacks(keepAliveTask);
        audioEngine.stopSessionCapture();
        renderLoading(getString(R.string.loading_applying));

        final DelayMath.CalibrationSolution sol = currentSolution;
        netExec.execute(() -> {
            StringBuilder log = new StringBuilder();
            try {
                boolean hasSendspin = false;
                for (DelayMath.SpeakerSolution s : sol.speakers) {
                    if (s.delayKind == DelayMath.DelayKind.SENDSPIN_STATIC_DELAY) {
                        hasSendspin = true;
                        break;
                    }
                }
                if (hasSendspin) {
                    Map<String, Double> offsets = DelayMath.buildSendspinApplyOffsets(sol);
                    JSONObject res = api.applyMeasurements(offsets);
                    JSONObject applied = res.optJSONObject("applied");
                    for (DelayMath.SpeakerSolution s : sol.speakers) {
                        if (s.delayKind == DelayMath.DelayKind.SENDSPIN_STATIC_DELAY) {
                            int val = (applied != null && applied.has(s.playerId))
                                    ? applied.optInt(s.playerId, s.targetConfigMs)
                                    : s.targetConfigMs;
                            log.append("✓ ").append(s.name)
                                    .append(" (static_delay): ")
                                    .append(s.previousConfigMs).append(" → ").append(val).append(" ms\n");
                        }
                    }
                }

                api.stopSession();
                sessionActive = false;

                for (DelayMath.SpeakerSolution s : sol.speakers) {
                    if (s.delayKind == DelayMath.DelayKind.SYNC_ADJUST && s.syncAdjustKey != null) {
                        api.savePlayerConfigValue(s.playerId, s.syncAdjustKey, s.targetConfigMs);
                        int readBack = api.readPlayerDelayValue(s.playerId, s.syncAdjustKey);
                        log.append("✓ ").append(s.name)
                                .append(" (sync_adjust): ")
                                .append(formatSignedMs(s.previousConfigMs))
                                .append(" → ").append(formatSignedMs(readBack)).append("\n");
                    } else if (s.delayKind == DelayMath.DelayKind.FIXED_MANUAL) {
                        log.append(getString(R.string.log_manual_item,
                                s.name, formatSignedMs(s.targetConfigMs))).append("\n");
                    }
                }

                List<MaApiClient.EligiblePlayer> refreshed = api.getEligiblePlayersEnriched();
                ui.post(() -> {
                    setKeepScreenOn(false);
                    eligiblePlayers = refreshed;
                    orphanSession = null;
                    lastApplyLog = log.toString().trim();
                    preselectEligiblePlayers();
                    vibrateSuccess();
                    toast(getString(R.string.toast_apply_success));
                    renderSelectScreen();
                });
            } catch (Exception e) {
                if (sessionActive) {
                    try {
                        api.stopSession();
                        sessionActive = false;
                    } catch (Exception ignored) {
                    }
                }
                ui.post(() -> {
                    setKeepScreenOn(false);
                    toast(getString(R.string.toast_apply_failed, e.getMessage()));
                    lastApplyLog = getString(R.string.log_apply_error, e.getMessage()) + "\n" + log;
                    refreshEligiblePlayers();
                });
            }
        });
    }

    // ==================== UI Helpers ====================

    private void renderLoading(String msg) {
        rootContainer.removeAllViews();
        LinearLayout box = makeCard(false);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(20), dp(36), dp(20), dp(36));
        ProgressBar pb = new ProgressBar(this);
        box.addView(pb);
        TextView tv = makeText(msg, 14, C_TEXT, false);
        tv.setGravity(Gravity.CENTER);
        box.addView(tv, marginTop(dp(14)));
        rootContainer.addView(box, marginTop(dp(40)));
    }

    private void addHeader(String title, String subtitle) {
        rootContainer.addView(makeText(title, 22, C_TEXT, true));
        TextView sub = makeText(subtitle, 12.5f, C_MUTED, false);
        sub.setPadding(0, dp(2), 0, dp(10));
        rootContainer.addView(sub);
    }

    private LinearLayout makeCard(boolean highlighted) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        card.setPadding(p, p, p, p);
        card.setBackground(makeRoundedBg(C_CARD, highlighted ? C_PRIMARY : C_BORDER, dp(12)));
        return card;
    }

    private GradientDrawable makeRoundedBg(int fillColor, int strokeColor, int radiusPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(radiusPx);
        if (strokeColor != 0) {
            gd.setStroke(dp(1), strokeColor);
        }
        return gd;
    }

    private TextView makeText(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private TextView makeLabel(String text) {
        TextView tv = makeText(text, 12.5f, C_MUTED, true);
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    private EditText makeInput(String initial, int inputType) {
        EditText et = new EditText(this);
        et.setText(initial);
        et.setInputType(inputType);
        et.setTextColor(C_TEXT);
        et.setHintTextColor(Color.parseColor("#475569"));
        et.setTextSize(14);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(makeRoundedBg(C_INPUT_BG, C_BORDER, dp(8)));
        return et;
    }

    private Button makeButton(String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(15);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(makeRoundedBg(bgColor, 0, dp(10)));
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        return b;
    }

    private Button makeSmallButton(String text, int bgColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(C_TEXT);
        b.setTextSize(13);
        b.setTypeface(null, Typeface.BOLD);
        b.setBackground(makeRoundedBg(bgColor, C_BORDER, dp(8)));
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setMinHeight(0);
        b.setMinimumHeight(dp(36));
        b.setMinWidth(0);
        b.setMinimumWidth(dp(64));
        return b;
    }

    private LinearLayout.LayoutParams marginTop(int topPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topPx;
        return lp;
    }

    private LinearLayout.LayoutParams weightParams(float weight, int rightMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.rightMargin = rightMarginPx;
        return lp;
    }

    private String findPlayerName(String playerId) {
        if (playerId == null) return "";
        for (MaApiClient.EligiblePlayer p : sessionPlayers) {
            if (p.playerId.equals(playerId)) return p.name;
        }
        return playerId;
    }

    private static String formatSignedMs(int ms) {
        if (ms > 0) return "+" + ms + " ms";
        return ms + " ms";
    }

    private void setKeepScreenOn(boolean keep) {
        if (keep) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void vibrateSuccess() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    v.vibrate(120);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
