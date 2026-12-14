package kr.ac.cbnu.senseloop;

import android.animation.AnimatorSet;
import android.animation.ValueAnimator;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.provider.Settings;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static kr.ac.cbnu.senseloop.GamePresentation.formatCoins;
import static kr.ac.cbnu.senseloop.GamePresentation.formatWholeCoinBalance;

import kr.ac.cbnu.senseloop.corebridge.CoreIntegration;
import kr.ac.cbnu.senseloop.corebridge.CorePermissions;
import kr.ac.cbnu.senseloop.corebridge.CoreUiAdapter;

/**
 * 4번 담당 Android Game UI/UX implementation preview.
 *
 * This Activity has NO authority to verify GPS, parse BLE, create/finish sessions,
 * decide a reward, or credit wallet balances. All scenario controls explicitly
 * simulate messages from Android Core or Backend. They NEVER call real endpoints.
 * Integration owner can send authoritative state through applySessionPresentation().
 */
public class MainActivity extends Activity {
    private enum Screen { MISSIONS, DETAIL, GPS, MINING, VERIFY, REWARD, ENDED, COLLECTION, SHOP, DEVELOPER }
    private enum ExplorationTab { RECOMMENDED, MANUAL, MAP }

    private static final int PREVIEW_MAX_HP = 75;
    /** Matches android:rotation on imgMiningPickaxe, so the tool returns to the same rest angle. */
    private static final float PICKAXE_REST_ROTATION = -24f;
    private static final UiSessionPolicy.Stage[] PREVIEW_STAGES = {
            UiSessionPolicy.Stage.GPS_PENDING,
            UiSessionPolicy.Stage.ACTIVE,
            UiSessionPolicy.Stage.HP_ZERO_VERIFYING,
            UiSessionPolicy.Stage.EVIDENCE_SUBMITTING,
            UiSessionPolicy.Stage.SUBMISSION_GRACE,
            UiSessionPolicy.Stage.RECEIVING,
            UiSessionPolicy.Stage.COMPLETION_PENDING,
            UiSessionPolicy.Stage.OBSERVATION_RECONCILIATION_PENDING,
            UiSessionPolicy.Stage.REWARD_PENDING,
            UiSessionPolicy.Stage.SUBMISSION_UNCONFIRMED,
            UiSessionPolicy.Stage.FAILED,
            UiSessionPolicy.Stage.CANCELLED,
            UiSessionPolicy.Stage.EXPIRED
    };

    private FrameLayout host;
    private LinearLayout bottomBar;
    private View stateOverlay;
    private Screen screen = Screen.MISSIONS;
    private UiSessionPolicy.Stage stage = UiSessionPolicy.Stage.GPS_PENDING;
    private String selectedSensor;
    private String selectedPlace;
    private Screen developerReturn = Screen.MISSIONS;
    private boolean developerSawSession;
    private String activeSessionId = null;
    private UiIntegrationContract.RewardSummary committedReward = null;
    private UiIntegrationContract.CollectionSnapshot liveCollection;
    private UiIntegrationContract.InventorySnapshot liveInventory;
    private ExplorationTab explorationTab = ExplorationTab.RECOMMENDED;
    private boolean detailFromManual;
    private CampusMapPanel campusMap;
    private boolean activityResumed;
    private boolean inventoryTab = false;
    private boolean gpsQualityOk = true;
    private boolean hasCoreMiningState = false;
    // Display-only signal steps from Core; they never decide a result.
    private boolean targetObserved;
    private boolean packetParsed;
    private boolean measurementValid;
    private boolean hasTimelyPersistedProof = true; // mock scenario state, not real evidence
    private boolean receiptPending;
    private boolean knownNotStored = true; // false for unconfirmed/reconciled/processed states
    private boolean liveFieldSession = true; // false: restore lookup / no Core field engine for this session
    private int miningHp = PREVIEW_MAX_HP;
    private int miningMaxHp = PREVIEW_MAX_HP;
    private int miningPickaxeLevel = 1;
    private String visitRemaining;
    private String activeRemaining;
    private UiIntegrationContract.RewardSummary previewReward;
    private boolean startAfterPermission;
    private boolean settlementPending = false;
    private boolean upgradePending = false;
    private boolean releasePending;
    private String lastReasonCode = null;
    private String pendingStartRequestId = null;
    private String rewardAnimatedSessionId = null;
    private boolean sawTaming;
    private String tamingSessionId;
    private boolean presentationVisible;
    private AnimatorSet tamingAnimation;
    private AnimatorSet escapeAnimation;
    private AnimatorSet impactAnimation;
    private AnimatorSet rewardAnimation;
    private UiIntegrationContract.Surface overlaySurface = null;
    private UiIntegrationContract integrations;
    private CoreUiAdapter coreAdapter;
    private UiIntegrationContract.GameSummary liveGame;
    private UiIntegrationContract.WalletSummary liveWallet;
    private Long hudBalanceUnits;
    private UiIntegrationContract.PickaxeSummary livePickaxe;
    private UiIntegrationContract.MissionItem liveSelectedMission;
    private List<UiIntegrationContract.MissionItem> liveRecommended;
    private List<UiIntegrationContract.MissionItem> liveManual;
    private WoodDialog cooldownDialog;
    private boolean gameLoadFailed;
    private boolean recommendedLoadFailed;
    private boolean manualLoadFailed;

    /** Interface installation is opt-in; UI preview works without credentials or API keys. */
    public void setIntegration(UiIntegrationContract integrations) {
        if (this.integrations == integrations) return;
        this.integrations = integrations;
        visibility(R.id.demoBanner, integrations == null);
        if (integrations != null) {
            previewReward = null;
            liveSelectedMission = null;
            selectedSensor = null;
            selectedPlace = null;
            activeSessionId = null;
            committedReward = null;
            resetMiningDisplay();
            pendingStartRequestId = null;
            show(Screen.MISSIONS);
            dispatch(UiIntegrationContract.Event.RESTORE_SESSIONS, "");
        }
    }

    /** Must be called only from validated Core/Backend responses on the UI thread. */
    public void applySessionPresentation(UiIntegrationContract.SessionPresentation viewState) {
        if (viewState == null || viewState.uiStage == null) return;
        runOnUiThread(() -> {
            stage = viewState.uiStage;
            if (stage == UiSessionPolicy.Stage.GPS_PENDING || viewState.liveFieldSession
                    || UiSessionPolicy.isTerminal(stage)) pendingStartRequestId = null;
            if (activeSessionId == null || !activeSessionId.equals(viewState.sessionId)) {
                committedReward = null; // Never reuse last session's reward in a new session.
                resetMiningDisplay();
                sawTaming = sawTaming && viewState.sessionId != null
                        && viewState.sessionId.equals(tamingSessionId);
            }
            activeSessionId = viewState.sessionId;
            lastReasonCode = viewState.reasonCode;
            receiptPending = viewState.storageBoundary == UiIntegrationContract.StorageBoundary.RECEIVED_PENDING;
            knownNotStored = viewState.storageBoundary ==
                    UiIntegrationContract.StorageBoundary.CONFIRMED_NOT_STORED;
            hasTimelyPersistedProof = viewState.persistedTimelyProof;
            liveFieldSession = viewState.liveFieldSession;
            if (screen == Screen.DEVELOPER) {
                developerSawSession = true;
                bindDeveloper();
            } else {
                showSessionScreen();
            }
        });
    }

    private void showSessionScreen() {
        Screen next;
        if (canRevealCommittedReward()) {
            next = Screen.REWARD;
        } else if (UiSessionPolicy.isTerminal(stage)) {
            next = stage == UiSessionPolicy.Stage.COMPLETED ? Screen.VERIFY : Screen.ENDED;
        } else if (UiSessionPolicy.needsLookupScreen(stage, liveFieldSession)) {
            next = Screen.VERIFY;
        } else if (stage == UiSessionPolicy.Stage.GPS_PENDING) {
            next = Screen.GPS;
        } else if (stage == UiSessionPolicy.Stage.ACTIVE) {
            next = Screen.MINING;
        } else {
            next = Screen.VERIFY;
        }
        if (screen == next) {
            switch (next) {
                case GPS: bindGps(); return;
                case MINING: updateMining(); return;
                case VERIFY: updateVerify(); return;
                case REWARD: return;
                case ENDED: bindEnded(); return;
                default: break;
            }
        }
        show(next);
    }

    /** Data-only callbacks. Live UI never substitutes demo fixtures for missing API responses. */
    public void applyGameSummary(UiIntegrationContract.GameSummary summary) {
        if (summary == null) return;
        runOnUiThread(() -> {
            liveGame = summary;
            hudBalanceUnits = summary.balanceUnits;
            bindGameHud();
            gameLoadFailed = false;
            if (screen == Screen.MISSIONS) bindMissions();
            if (screen == Screen.DETAIL) bindDetail();
        });
    }

    public void applyMissionList(boolean manual, List<UiIntegrationContract.MissionItem> missions) {
        if (missions == null) return;
        runOnUiThread(() -> {
            if (manual) {
                liveManual = missions;
                manualLoadFailed = false;
            } else {
                liveRecommended = missions;
                recommendedLoadFailed = false;
            }
            if (screen == Screen.MISSIONS) renderMissionList();
            if (screen == Screen.DETAIL && detailFromManual == manual && selectedSensor != null) {
                liveSelectedMission = null;
                for (UiIntegrationContract.MissionItem mission : missions) {
                    if (selectedSensor.equals(mission.sensorId)) {
                        liveSelectedMission = mission;
                        break;
                    }
                }
                bindDetail();
                if (cooldownDialog != null && liveSelectedMission != null
                        && liveSelectedMission.cooldownRemainingMs > 0) {
                    cooldownDialog.setMessage(missionAvailability(liveSelectedMission));
                }
            }
        });
    }

    public void applyExplorationLoadFailure(UiIntegrationContract.Event event) {
        runOnUiThread(() -> {
            switch (event) {
                case LOAD_GAME: gameLoadFailed = true; break;
                case LOAD_MANUAL: manualLoadFailed = true; break;
                case LOAD_RECOMMENDED: recommendedLoadFailed = true; break;
                default: return;
            }
            if (screen == Screen.MISSIONS) renderMissionList();
            if (screen == Screen.DETAIL) bindDetail();
        });
    }

    public void applyWalletSummary(UiIntegrationContract.WalletSummary summary) {
        if (summary == null) return;
        runOnUiThread(() -> {
            liveWallet = summary;
            hudBalanceUnits = summary.balanceUnits;
            hideSurfaceState(UiIntegrationContract.Surface.WALLET);
            bindGameHud();
            settlementPending = false;
            if (screen == Screen.SHOP) bindShop();
        });
    }

    public void applyPickaxeSummary(UiIntegrationContract.PickaxeSummary summary) {
        if (summary == null) return;
        runOnUiThread(() -> {
            livePickaxe = summary;
            hideSurfaceState(UiIntegrationContract.Surface.PICKAXE);
            if (screen == Screen.SHOP) bindShop();
        });
    }

    public void applyCollectionSnapshot(UiIntegrationContract.CollectionSnapshot snapshot) {
        if (snapshot == null) return;
        runOnUiThread(() -> {
            liveCollection = snapshot;
            bindGameHud();
            hideSurfaceState(UiIntegrationContract.Surface.COLLECTION);
            if (screen == Screen.COLLECTION && !inventoryTab) populateCollection();
        });
    }

    public void applyInventorySnapshot(UiIntegrationContract.InventorySnapshot snapshot) {
        if (snapshot == null) return;
        runOnUiThread(() -> {
            liveInventory = snapshot;
            bindGameHud();
            hideSurfaceState(UiIntegrationContract.Surface.INVENTORY);
            if (screen == Screen.COLLECTION && inventoryTab) populateCollection();
        });
    }

    /** Loading/empty/error is explicit and never replaced by stale demo content. */
    public void applySurfaceState(UiIntegrationContract.Surface surface,
                                  UiIntegrationContract.LoadState loadState, String message) {
        if (surface == null || loadState == null) return;
        runOnUiThread(() -> {
            if (!surfaceMatchesScreen(surface)) return;
            if (loadState == UiIntegrationContract.LoadState.CONTENT ||
                    loadState == UiIntegrationContract.LoadState.IDLE) {
                hideSurfaceState(surface);
            } else {
                showSurfaceState(surface, loadState, message);
            }
        });
    }

    /** Mutation callbacks only unlock UI; authoritative snapshots update assets and balances. */
    public void applyMutationResult(UiIntegrationContract.MutationResult result) {
        if (result == null) return;
        runOnUiThread(() -> {
            boolean confirmed = !"OUTCOME_UNKNOWN".equals(result.errorCode);
            switch (result.event) {
                case SETTLE_PRODUCTION:
                    settlementPending = false;
                    break;
                case UPGRADE_PICKAXE:
                    upgradePending = false;
                    if (confirmed) livePickaxe = null;
                    break;
                case RELEASE_INSTANCE:
                    releasePending = false;
                    if (confirmed) {
                        liveCollection = null;
                        liveInventory = null;
                        if (screen == Screen.COLLECTION) populateCollection();
                    }
                    break;
                default:
                    return;
            }
            if (confirmed && integrations != null) {
                // Both successful and rejected economy requests can affect the authoritative wallet.
                liveWallet = null;
                dispatch(UiIntegrationContract.Event.LOAD_WALLET, "");
                dispatch(UiIntegrationContract.Event.LOAD_GAME, "");
                if (result.event == UiIntegrationContract.Event.UPGRADE_PICKAXE) {
                    dispatch(UiIntegrationContract.Event.LOAD_PICKAXE, "");
                }
            }
            if (screen == Screen.SHOP) bindShop();
            msg(result.success ? "완료했어요." : mutationErrorMessage(result.errorCode));
        });
    }

    public void applyCoreMiningDisplay(UiIntegrationContract.MiningPresentation state) {
        applyCoreMiningDisplay(null, state);
    }

    public void applyCoreMiningDisplay(String sessionId, UiIntegrationContract.MiningPresentation state) {
        if (state == null) return;
        runOnUiThread(() -> {
            if (sessionId != null && !sessionId.equals(activeSessionId)) return;
            int previousCracks = UiSessionPolicy.eggCracks(miningHp, miningMaxHp);
            int previousHp = miningHp;
            boolean hadMiningDisplay = hasCoreMiningState;
            if (state.maxHp > 0) miningMaxHp = state.maxHp;
            miningHp = Math.max(0, Math.min(miningMaxHp, state.hp));
            miningPickaxeLevel = state.pickaxeLevel;
            gpsQualityOk = state.validGps;
            targetObserved = state.targetObserved;
            packetParsed = state.packetParsed;
            measurementValid = state.measurementValid;
            hasCoreMiningState = true;
            if (stage == UiSessionPolicy.Stage.GPS_PENDING) {
                visitRemaining = remainingTime(state.activeRemainingText);
                if (screen == Screen.GPS) updateVisitTimer();
            } else if (stage == UiSessionPolicy.Stage.ACTIVE) {
                activeRemaining = remainingTime(state.activeRemainingText);
                if (screen != Screen.MINING) return;
                updateMining();
                if (hadMiningDisplay && previousCracks < UiSessionPolicy.eggCracks(miningHp, miningMaxHp)) {
                    animateEggImpact(previousHp - miningHp);
                }
            }
        });
    }

    private String remainingTime(String value) {
        if (value == null) return null;
        String time = value.substring(value.lastIndexOf(' ') + 1);
        return time.matches("[0-9]+:[0-5][0-9]") ? time : null;
    }

    private void resetMiningDisplay() {
        hasCoreMiningState = false;
        miningMaxHp = PREVIEW_MAX_HP;
        miningHp = miningMaxHp;
        miningPickaxeLevel = 1;
        gpsQualityOk = true;
        targetObserved = false;
        packetParsed = false;
        measurementValid = false;
        visitRemaining = null;
        activeRemaining = null;
    }

    public void showStartError(String backendErrorCode) {
        runOnUiThread(() -> {
            if (screen != Screen.DETAIL) return;
            pendingStartRequestId = null;
            bindDetail();
            String notice;
            switch (backendErrorCode == null ? "" : backendErrorCode) {
                case "PERMISSION_REQUIRED": notice = "위치와 근처 기기 권한을 허용해 주세요."; break;
                case "BLUETOOTH_OFF": notice = "블루투스를 켠 뒤 다시 시작해 주세요."; break;
                case "LOCATION_SERVICE_OFF": notice = "휴대폰의 위치 서비스를 켜 주세요."; break;
                case "SESSION_ALREADY_OCCUPIED": notice = "진행 중인 탐험을 먼저 확인해 주세요."; break;
                case "MONSTER_CAPACITY_REACHED": notice = "보관함이 가득 찼어요. 빈자리를 만들어 주세요."; break;
                case "CONFIG_VERSION_MISMATCH": notice = "앱을 업데이트한 뒤 다시 시도해 주세요."; break;
                case "MISSION_COOLDOWN":
                    notice = liveSelectedMission != null && liveSelectedMission.cooldownRemainingMs > 0
                            ? missionAvailability(liveSelectedMission)
                            : "이곳은 다음 탐험을 준비 중이에요. 목록에서 남은 대기 시간을 확인해 주세요.";
                    break;
                case "MISSION_UNAVAILABLE": notice = "지금은 이곳을 탐험할 수 없어요. 다른 장소를 골라 보세요."; break;
                default: notice = "탐험을 시작하지 못했어요. 잠시 후 다시 시도해 주세요.";
            }
            WoodDialog dialog = WoodDialog.with(this).title("탐험을 시작할 수 없어요")
                    .message(notice).button("확인", WoodDialog.Tone.BLUE, null);
            if ("MISSION_COOLDOWN".equals(backendErrorCode)) {
                cooldownDialog = dialog;
                dialog.onDismiss(() -> {
                    if (cooldownDialog == dialog) cooldownDialog = null;
                });
            }
            dialog.show();
            if ("MISSION_COOLDOWN".equals(backendErrorCode) || "MISSION_UNAVAILABLE".equals(backendErrorCode)) {
                liveSelectedMission = null;
                bindDetail();
                reloadExplorationLists();
            }
        });
    }

    /** Legacy presentation callback. Technical descriptions are excluded from player screens. */
    public void applyCoreMiningDisplay(int hp, boolean validGps,
                                       String gpsBleDescription, String evidenceDescription) {
        runOnUiThread(() -> applyCoreMiningDisplay(new UiIntegrationContract.MiningPresentation(
                hp, miningMaxHp, miningPickaxeLevel, validGps, false, false, false, null, null, null)));
    }

    /** Only a committed reward for the current server-confirmed session can open the live reveal. */
    public void applyCommittedReward(UiIntegrationContract.RewardSummary reward) {
        if (reward == null || reward.speciesId == null || reward.speciesId.trim().isEmpty()) return;
        runOnUiThread(() -> {
            if (integrations == null || activeSessionId == null || !activeSessionId.equals(reward.sessionId)) return;
            committedReward = reward;
            if (canRevealCommittedReward()) {
                if (screen == Screen.REWARD) bindReward();
                else if (screen != Screen.DEVELOPER) show(Screen.REWARD);
            }
        });
    }

    private boolean canRevealCommittedReward() {
        return committedReward != null &&
                UiSessionPolicy.canRevealReward(stage, activeSessionId, committedReward.sessionId);
    }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            tamingSessionId = savedInstanceState.getString("presentationSession");
            sawTaming = savedInstanceState.getBoolean("sawTaming");
        }
        setContentView(R.layout.activity_main);
        host = findViewById(R.id.contentHost);
        bottomBar = findViewById(R.id.bottomBar);
        stateOverlay = findViewById(R.id.stateOverlay);
        applySystemBarPadding();
        click(R.id.navMissions, () -> show(Screen.MISSIONS));
        click(R.id.navCollection, () -> show(Screen.COLLECTION));
        click(R.id.navShop, () -> show(Screen.SHOP));
        click(R.id.btnStateRetry, this::retryVisibleSurface);
        visibility(R.id.btnDeveloper, debugBuild());
        click(R.id.btnDeveloper, () -> {
            if (screen == Screen.DEVELOPER) {
                returnFromDeveloper();
            } else {
                developerReturn = screen;
                developerSawSession = false;
                show(Screen.DEVELOPER);
            }
        });
        // Never auto-resume mining when the Activity or process restarts.
        // Core/Backend must check server occupancy and persisted original session before any resume.
        if (BuildConfig.SENSELOOP_LIVE_BACKEND) {
            coreAdapter = CoreIntegration.install(this);
        } else {
            show(Screen.MISSIONS);
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("presentationSession", tamingSessionId);
        out.putBoolean("sawTaming", sawTaming);
        super.onSaveInstanceState(out);
    }

    @Override protected void onStop() {
        presentationVisible = false;
        if (campusMap != null) campusMap.stop();
        stopPresentationAnimations();
        super.onStop();
    }

    @Override protected void onStart() {
        super.onStart();
        presentationVisible = true;
        if (campusMap != null && explorationTab == ExplorationTab.MAP) campusMap.start();
        if (screen == Screen.VERIFY) updateVerify();
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        if (campusMap != null && explorationTab == ExplorationTab.MAP) campusMap.resume();
    }

    @Override protected void onPause() {
        activityResumed = false;
        if (campusMap != null) campusMap.pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (campusMap != null) campusMap.destroy();
        stopPresentationAnimations();
        CoreIntegration.uninstall(coreAdapter);
        super.onDestroy();
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        if (campusMap != null) campusMap.onLowMemory();
    }

    private void applySystemBarPadding() {
        // Android 15 / targetSdk 35 enforces edge-to-edge. Honor the real OS insets.
        if (Build.VERSION.SDK_INT >= 35) {
            View root = findViewById(android.R.id.content);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
    }

    private void dispatch(UiIntegrationContract.Event event, String id) {
        if (integrations == null) {
            msg("미리보기에서는 이 기능을 사용할 수 없어요.");
            return;
        }
        integrations.dispatch(event, id);
    }

    private void show(Screen next) {
        if (campusMap != null) {
            campusMap.destroy();
            campusMap = null;
        }
        stopPresentationAnimations();
        screen = next;
        hideSurfaceState(null);
        final int layout;
        switch (next) {
            case DETAIL: layout = R.layout.screen_detail; break;
            case GPS: layout = R.layout.screen_gps; break;
            case MINING: layout = R.layout.screen_mining; break;
            case VERIFY: layout = R.layout.screen_verify; break;
            case REWARD: layout = R.layout.screen_reward; break;
            case ENDED: layout = R.layout.screen_ended; break;
            case COLLECTION: layout = R.layout.screen_collection; break;
            case SHOP: layout = R.layout.screen_shop; break;
            case DEVELOPER: layout = R.layout.screen_developer; break;
            default: layout = R.layout.screen_missions;
        }
        host.removeAllViews();
        View content = getLayoutInflater().inflate(layout, host, false);
        host.addView(content);
        // User must remain in foreground during GPS/ACTIVE/HP_ZERO_VERIFYING.
        boolean missionForeground = next == Screen.GPS || next == Screen.MINING ||
                (next == Screen.VERIFY && stage == UiSessionPolicy.Stage.HP_ZERO_VERIFYING);
        bottomBar.setVisibility(missionForeground || next == Screen.DEVELOPER ? View.GONE : View.VISIBLE);
        updateBottomNavigation(next);
        bindGameHud();
        switch (next) {
            case MISSIONS:
                reloadExplorationLists();
                bindMissions();
                break;
            case DETAIL: bindDetail(); break;
            case GPS: bindGps(); break;
            case MINING: bindMining(); break;
            case VERIFY: bindVerify(); break;
            case REWARD: bindReward(); break;
            case ENDED: bindEnded(); break;
            case COLLECTION: bindCollection(); break;
            case SHOP:
                bindShop();
                if (integrations != null) loadShop();
                break;
            case DEVELOPER: bindDeveloper(); break;
        }
    }

    /** Presentation of already received server data; does not fetch or award anything. */
    private void bindGameHud() {
        TextView coins = findViewById(R.id.txtHudCoins);
        if (coins != null) {
            coins.setText(integrations == null ? "—"
                    : hudBalanceUnits != null ? formatWholeCoinBalance(hudBalanceUnits)
                    : screen == Screen.REWARD ? "미확인" : "…");
            coins.setContentDescription(integrations == null ? "미리보기 · 코인 —"
                    : hudBalanceUnits != null ? coins.getText() + " 코인"
                    : screen == Screen.REWARD ? "잔액 미확인" : "코인 확인 중");
        }
        ProgressBar collection = findViewById(R.id.progressHudCollection);
        if (collection != null) {
            if (liveCollection != null && !liveCollection.slots.isEmpty()) {
                int discovered = 0;
                for (UiIntegrationContract.CollectionSlot slot : liveCollection.slots) {
                    if (slot.discovered) discovered++;
                }
                setText(R.id.txtHudCollection, discovered + " / " + liveCollection.slots.size());
                collection.setMax(liveCollection.slots.size());
                collection.setProgress(discovered);
                collection.setVisibility(View.VISIBLE);
            } else {
                setText(R.id.txtHudCollection, "—");
                collection.setVisibility(View.INVISIBLE);
            }
        }
        ProgressBar inventory = findViewById(R.id.progressHudInventory);
        if (inventory != null) {
            int owned = liveInventory != null ? liveInventory.instances.size() : liveGame != null ? liveGame.ownedCount : -1;
            int capacity = liveInventory != null ? liveInventory.capacity : 20;
            boolean full = owned >= 0 && capacity > 0 && owned >= capacity;
            setText(R.id.txtHudInventory, owned >= 0 ? owned + " / " + capacity : "—");
            TextView inventoryText = findViewById(R.id.txtHudInventory);
            inventoryText.setTextColor(getColor(full ? R.color.coral_text : R.color.white));
            inventory.setProgressDrawable(getDrawable(full ? R.drawable.progress_hud_coral : R.drawable.progress_hud_mint));
            inventory.setVisibility(owned >= 0 && capacity > 0 ? View.VISIBLE : View.INVISIBLE);
            inventory.setMax(Math.max(1, capacity));
            inventory.setProgress(Math.max(0, owned));
        }
    }

    private void bindMissions() {
        visibility(R.id.txtWalletSummary, false);
        if (liveGame != null) {
            setText(R.id.txtWalletSummary, formatCoins(liveGame.balanceUnits)
                    + " 코인 · 몬스터 " + liveGame.ownedCount + "마리");
        }
        visibility(R.id.btnSessionRecovery, integrations != null && sessionToCheck() != null);
        click(R.id.btnSessionRecovery, this::refreshExploration);
        click(R.id.btnRecommended, () -> selectMissionTab(ExplorationTab.RECOMMENDED));
        click(R.id.btnManual, () -> selectMissionTab(ExplorationTab.MANUAL));
        click(R.id.btnCampusMap, () -> selectMissionTab(ExplorationTab.MAP));
        renderMissionList();
    }

    /** Refresh only on navigation, never from data-binding callbacks. */
    private void reloadExplorationLists() {
        if (integrations == null) return;
        liveRecommended = null;
        liveManual = null;
        liveSelectedMission = null;
        gameLoadFailed = false;
        recommendedLoadFailed = false;
        manualLoadFailed = false;
        dispatch(UiIntegrationContract.Event.LOAD_GAME, "");
        dispatch(UiIntegrationContract.Event.LOAD_RECOMMENDED, "");
        dispatch(UiIntegrationContract.Event.LOAD_MANUAL, "");
    }

    private void selectMissionTab(ExplorationTab tab) {
        explorationTab = tab;
        if (integrations != null) {
            if (tab == ExplorationTab.MAP) {
                reloadExplorationLists();
            } else {
                boolean manual = tab == ExplorationTab.MANUAL;
                if (manual) liveManual = null;
                else liveRecommended = null;
                dispatch(UiIntegrationContract.Event.LOAD_GAME, "");
                dispatch(manual ? UiIntegrationContract.Event.LOAD_MANUAL : UiIntegrationContract.Event.LOAD_RECOMMENDED, "");
            }
        }
        renderMissionList();
    }

    private void renderMissionList() {
        LinearLayout list = findViewById(R.id.dynamicMissionList);
        if (list == null) return;
        boolean showMap = explorationTab == ExplorationTab.MAP;
        boolean manualTab = explorationTab == ExplorationTab.MANUAL;
        findViewById(R.id.btnRecommended).setSelected(explorationTab == ExplorationTab.RECOMMENDED);
        findViewById(R.id.btnManual).setSelected(manualTab);
        findViewById(R.id.btnCampusMap).setSelected(showMap);
        visibility(R.id.explorationListScroll, !showMap);
        visibility(R.id.explorationMapPanel, showMap);
        if (showMap) {
            hideSurfaceState(UiIntegrationContract.Surface.MISSIONS);
            if (campusMap == null) {
                campusMap = new CampusMapPanel(this, findViewById(R.id.explorationMapPanel),
                        this::openMapMission, () -> selectMissionTab(ExplorationTab.MAP));
            }
            List<UiIntegrationContract.MissionItem> recommended = integrations == null ? Collections.emptyList() : liveRecommended;
            List<UiIntegrationContract.MissionItem> manual = integrations == null ? Collections.emptyList() : liveManual;
            campusMap.setMissions(recommended, manual, recommendedLoadFailed || manualLoadFailed,
                    mapBlockReason());
            if (presentationVisible) campusMap.start();
            if (activityResumed) campusMap.resume();
            return;
        }
        if (campusMap != null) campusMap.stop();
        list.removeAllViews();
        bindInventoryFullCard();
        if (integrations == null) {
            if (manualTab) {
                addExploration(list, "캠퍼스 남쪽 산책로", "산책로를 따라 알을 찾아보세요.", null);
            } else {
                addExploration(list, "도서관 뒤편", "진로창업본부 입구 근처에서 알을 찾아보세요.", null);
                addExploration(list, "공학관 앞마당", "공학관 앞 광장을 둘러보세요.", null);
            }
            return;
        }
        if (explorationLoadFailed()) {
            showSurfaceState(UiIntegrationContract.Surface.MISSIONS, UiIntegrationContract.LoadState.ERROR, null);
        } else {
            hideSurfaceState(UiIntegrationContract.Surface.MISSIONS);
        }
        List<UiIntegrationContract.MissionItem> data = manualTab ? liveManual : liveRecommended;
        if (data == null || data.isEmpty()) {
            TextView message = new TextView(this);
            message.setTextAppearance(R.style.StageNote);
            message.setGravity(android.view.Gravity.CENTER);
            message.setPadding(dp(12), dp(14), dp(12), dp(14));
            message.setText(data == null ? "탐험 장소를 불러오는 중이에요."
                    : manualTab ? "지금 고를 수 있는 장소가 없어요."
                    : "추천 장소가 없어요. 직접 장소를 골라 보세요.");
            list.addView(message);
            return;
        }
        for (UiIntegrationContract.MissionItem item : data) {
            addExploration(list, placeName(item.locationName),
                    GamePresentation.missionLabel(item) + "\n" + missionAvailability(item), item);
        }
    }

    private boolean explorationLoadFailed() {
        boolean manual = screen == Screen.DETAIL ? detailFromManual : explorationTab == ExplorationTab.MANUAL;
        return gameLoadFailed || (manual ? manualLoadFailed : recommendedLoadFailed);
    }

    private String mapBlockReason() {
        if (integrations == null) return "";
        if (gameLoadFailed) return "게임 정보를 불러오지 못했어요. 지도 탭을 다시 눌러 주세요.";
        if (liveGame == null || pendingStartRequestId != null) return "탐험 가능 여부를 확인하고 있어요.";
        if (liveGame.activeSessionId != null) return "진행 중인 탐험을 먼저 확인해 주세요.";
        if (inventoryFull()) return "보관함이 가득 찼어요. 빈자리를 만들어 주세요.";
        return "";
    }

    private void openMapMission(UiIntegrationContract.MissionItem item) {
        if (screen != Screen.MISSIONS || explorationTab != ExplorationTab.MAP
                || !mapBlockReason().isEmpty() || !UiMissionPolicy.canSelect(item)) return;
        boolean manual = "MANUAL_ONLY".equals(item.participationMode);
        List<UiIntegrationContract.MissionItem> current = manual ? liveManual : liveRecommended;
        if (current == null || !current.contains(item)) return;
        openMission(item, placeName(item.locationName), manual);
    }

    private void openMission(UiIntegrationContract.MissionItem item, String place, boolean manual) {
        detailFromManual = manual;
        liveSelectedMission = item;
        selectedSensor = item == null ? null : item.sensorId;
        selectedPlace = place;
        show(Screen.DETAIL);
    }

    private void addExploration(LinearLayout list, String place, String hint,
                                UiIntegrationContract.MissionItem item) {
        View card = getLayoutInflater().inflate(R.layout.item_exploration, list, false);
        TextView title = card.findViewById(R.id.txtExplorePlace);
        TextView description = card.findViewById(R.id.txtExploreHint);
        Button open = card.findViewById(R.id.btnOpenExplore);
        title.setText(place);
        description.setText(hint);
        open.setContentDescription(place + " 탐험 보기");
        if (item != null && item.cooldownRemainingMs > 0) {
            // The place is resting: show the wait on the card instead of the start button.
            long minutes = (item.cooldownRemainingMs + 59_999) / 60_000;
            open.setVisibility(View.GONE);
            card.findViewById(R.id.exploreCooldownPit).setVisibility(View.VISIBLE);
            ((TextView) card.findViewById(R.id.txtExploreCooldown)).setText(minutes + "분");
            card.findViewById(R.id.imgExploreEgg).setAlpha(.5f);
            description.setText(minutes + "분 뒤 다시 열려요");
            description.setTextColor(0xFF8A4B00);
        } else if (item != null) {
            open.setEnabled(UiMissionPolicy.canSelect(item) && !inventoryFull());
        }
        open.setOnClickListener(v -> openMission(item, place, explorationTab == ExplorationTab.MANUAL));
        list.addView(card);
    }

    private boolean inventoryFull() {
        return liveGame != null && liveGame.ownedCount + liveGame.reservedCount >= 20;
    }

    /** The warning card appears only when server data says the inventory has no room. */
    private void bindInventoryFullCard() {
        View card = findViewById(R.id.inventoryFullCard);
        if (card == null) return;
        card.setVisibility(integrations != null && inventoryFull() ? View.VISIBLE : View.GONE);
        click(R.id.btnInventoryFullOpen, () -> {
            inventoryTab = true;
            show(Screen.COLLECTION);
        });
    }

    static String placeName(String value) {
        if (value == null || value.trim().isEmpty()) return "탐험 장소";
        return value.replace("도서관 뒷편", "도서관 뒤편");
    }

    static String missionAvailability(UiIntegrationContract.MissionItem item) {
        if (item.cooldownRemainingMs > 0) {
            long minutes = (item.cooldownRemainingMs + 59_999) / 60_000;
            return "약 " + minutes + "분 후에 다시 탐험할 수 있어요.";
        }
        if ("MISSION_COOLDOWN".equals(item.unavailableReason)) return "다음 탐험을 준비 중이에요. 잠시 후 다시 확인해 주세요.";
        if (UiMissionPolicy.canSelect(item)) return "이곳에서 알을 찾아보세요.";
        if ("SESSION_ALREADY_OCCUPIED".equals(item.unavailableReason)) return "진행 중인 탐험을 먼저 확인해 주세요.";
        if ("MONSTER_CAPACITY_REACHED".equals(item.unavailableReason)) return "몬스터 보관함이 가득 찼어요.";
        return "지금은 이곳을 탐험할 수 없어요.";
    }

    private void bindDetail() {
        setText(R.id.txtLocation, placeName(selectedPlace));
        Button start = findViewById(R.id.btnStart);
        if (integrations == null) {
            start.setText("탐험 미리보기");
        } else {
            UiIntegrationContract.MissionItem item = liveSelectedMission;
            boolean ready = UiMissionPolicy.canSelect(item) && liveGame != null
                    && liveGame.activeSessionId == null && liveGame.ownedCount + liveGame.reservedCount < 20
                    && pendingStartRequestId == null && !explorationLoadFailed();
            start.setEnabled(ready);
            start.setText(pendingStartRequestId == null ? "탐험 시작" : "탐험 준비 중…");
            if (explorationLoadFailed()) {
                setText(R.id.txtExploreDirections, "탐험 목록으로 돌아가 연결을 다시 시도해 주세요.");
            } else if (item == null) {
                setText(R.id.txtExploreDirections, "탐험 가능 여부를 확인하고 있어요.");
            } else if (!UiMissionPolicy.canSelect(item)) {
                setText(R.id.txtExploreDirections, missionAvailability(item));
            } else if (liveGame != null && liveGame.activeSessionId != null) {
                setText(R.id.txtExploreDirections, "진행 중인 탐험을 먼저 확인해 주세요.");
            } else if (liveGame != null && liveGame.ownedCount + liveGame.reservedCount >= 20) {
                setText(R.id.txtExploreDirections, "보관함에 자리를 비우면 탐험할 수 있어요.");
            } else {
                setText(R.id.txtExploreDirections, "이 장소에 도착하면 알을 찾을 수 있어요.");
            }
        }
        click(R.id.btnStart, this::startExploration);
        click(R.id.btnDetailBack, () -> show(Screen.MISSIONS));
    }

    private void startExploration() {
        if (integrations == null) {
            sawTaming = false;
            resetMiningDisplay();
            knownNotStored = true;
            previewReward = null;
            stage = UiSessionPolicy.Stage.GPS_PENDING;
            show(Screen.GPS);
            return;
        }
        if (pendingStartRequestId != null || selectedSensor == null
                || !UiMissionPolicy.canSelect(liveSelectedMission) || explorationLoadFailed()
                || liveGame == null || liveGame.activeSessionId != null
                || liveGame.ownedCount + liveGame.reservedCount >= 20) return;
        if (!CorePermissions.granted(this)) {
            WoodDialog.with(this)
                    .title("탐험에 필요한 권한")
                    .art(R.drawable.icon_gps, R.drawable.tile_normal, false, null)
                    .message("정확한 위치로 탐험 장소에 도착했는지 확인해요. "
                            + "블루투스는 알을 찾는 데 필요한 주변 기기 신호를 받는 데 사용해요.")
                    .button("나중에", WoodDialog.Tone.CREAM, null)
                    .button("권한 허용", WoodDialog.Tone.BLUE, () -> {
                        startAfterPermission = true;
                        CorePermissions.requestIfMissing(this);
                    }).show();
            return;
        }
        pendingStartRequestId = UUID.randomUUID().toString();
        bindDetail();
        integrations.dispatch(new UiIntegrationContract.ActionRequest(
                UiIntegrationContract.Event.START_MISSION, selectedSensor, pendingStartRequestId,
                liveSelectedMission == null ? null : liveSelectedMission.listId));
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == CampusMapPanel.LOCATION_PERMISSION_REQUEST) {
            if (campusMap != null && explorationTab == ExplorationTab.MAP) campusMap.onLocationPermissionResult();
            return;
        }
        if (requestCode != CorePermissions.REQUEST_CODE || !startAfterPermission) return;
        startAfterPermission = false;
        if (screen != Screen.DETAIL) return;
        if (CorePermissions.granted(this)) {
            Button start = findViewById(R.id.btnStart);
            if (start.isEnabled()) startExploration();
        } else {
            WoodDialog.with(this)
                    .title("권한이 필요해요")
                    .message("탐험을 시작하려면 설정에서 정확한 위치와 근처 기기 권한을 허용해 주세요.")
                    .button("닫기", WoodDialog.Tone.CREAM, null)
                    .button("설정 열기", WoodDialog.Tone.BLUE, () -> startActivity(new Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null))))
                    .show();
        }
    }

    private void bindGps() {
        setText(R.id.txtGpsPlace, placeName(selectedPlace));
        updateVisitTimer();
        visibility(R.id.btnGpsCancel, UiSessionPolicy.canRequestCancel(stage, knownNotStored || receiptPending));
        click(R.id.btnGpsApprove, () -> {
            if (integrations != null) {
                setText(R.id.txtGpsStatus, "도착을 확인하고 있어요. 잠시 그 자리에 머물러 주세요.");
                dispatch(UiIntegrationContract.Event.REQUEST_GPS_AUTH, selectedSensor == null ? "" : selectedSensor);
            } else {
                stage = UiSessionPolicy.Stage.ACTIVE;
                show(Screen.MINING);
            }
        });
        click(R.id.btnGpsCancel, this::requestCancel);
    }

    private void updateVisitTimer() {
        showTimer(visitRemaining, "도착까지 남은 시간 ");
    }

    /** The timer pit in the header shows mm:ss only while Core reports a remaining time. */
    private void showTimer(String remaining, String spokenPrefix) {
        visibility(R.id.timerPit, remaining != null);
        if (remaining == null) return;
        setText(R.id.txtTimer, remaining);
        View pit = findViewById(R.id.timerPit);
        if (pit != null) pit.setContentDescription(spokenPrefix + remaining);
    }

    private void bindMining() {
        setText(R.id.txtMiningPlace, placeName(selectedPlace));
        visibility(R.id.btnPreviewMine, integrations == null);
        click(R.id.btnPreviewMine, this::tapPreviewEgg);
        click(R.id.btnMiningCancel, this::requestCancel);
        updateMining();
    }

    private void tapPreviewEgg() {
        if (integrations != null || !UiSessionPolicy.canMine(stage, gpsQualityOk)) return;
        miningHp = Math.max(0, miningHp - 15);
        if (miningHp == 0) {
            stage = UiSessionPolicy.Stage.HP_ZERO_VERIFYING;
            show(Screen.VERIFY);
        } else {
            updateMining();
            animateEggImpact(15);
        }
    }

    private void updateMining() {
        boolean loading = integrations != null && !hasCoreMiningState;
        setText(R.id.txtMiningGuidance, loading ? "채굴을 준비하고 있어요."
                : !gpsQualityOk ? "위치를 확인하고 있어요. 알 근처에 잠시 머물러 주세요."
                : integrations == null ? "곡괭이로 알을 두드려 보세요."
                : "알이 깨어날 때까지 이곳에 머물러 주세요.");
        setText(R.id.txtMiningHp, loading ? "—" : miningHp + " / " + miningMaxHp);
        ProgressBar progress = findViewById(R.id.progressHp);
        if (progress != null) {
            // The bar shows the egg's remaining HP, so it empties as the egg cracks.
            progress.setIndeterminate(false);
            progress.setMax(Math.max(1, miningMaxHp));
            progress.setProgress(loading ? miningMaxHp : miningHp);
        }
        ImageView egg = findViewById(R.id.imgEgg);
        if (egg != null) {
            int cracks = loading ? 0 : UiSessionPolicy.eggCracks(miningHp, miningMaxHp);
            egg.setImageResource(cracks == 0 ? R.drawable.egg_0 : cracks == 1 ? R.drawable.egg_1
                    : cracks == 2 ? R.drawable.egg_2 : R.drawable.egg_3);
        }
        ImageView pickaxe = findViewById(R.id.imgMiningPickaxe);
        if (pickaxe != null) pickaxe.setImageResource(pickaxeDrawable(miningPickaxeLevel));
        setText(R.id.txtMiningPower, "곡괭이 Lv." + miningPickaxeLevel + " · 초당 "
                + pickaxeDps(miningPickaxeLevel) + "씩 깨져요");
        setText(R.id.txtMiningLocation, !loading && gpsQualityOk ? "위치 범위 안" : "위치를 확인하고 있어요");
        boolean preview = integrations == null;
        boolean[] done = {
                !loading && (preview || targetObserved),
                !loading && (preview || packetParsed),
                !loading && !preview && measurementValid
        };
        bindSignalStep(R.id.stepFound, "신호 발견", done, 0, loading);
        bindSignalStep(R.id.stepRead, "내용 읽음", done, 1, loading);
        bindSignalStep(R.id.stepMeasure, done[2] ? "측정값 확인" : "측정값 확인 중", done, 2, loading);
        showTimer(activeRemaining, "남은 탐험 시간 ");
        visibility(R.id.btnMiningCancel, UiSessionPolicy.canRequestCancel(stage, knownNotStored || receiptPending));
    }

    /** One step of the signal row. The first step that is not done yet is the current one. */
    private void bindSignalStep(int id, String label, boolean[] done, int index, boolean loading) {
        View step = findViewById(id);
        if (step == null) return;
        int current = -1;
        for (int i = 0; i < done.length; i++) {
            if (!done[i]) { current = i; break; }
        }
        ImageView dot = step.findViewById(R.id.stepDot);
        dot.setImageResource(done[index] ? R.drawable.step_done
                : !loading && index == current ? R.drawable.step_now : R.drawable.step_wait);
        TextView text = step.findViewById(R.id.stepLabel);
        text.setText(label);
        text.setTextColor(getColor(done[index] || (!loading && index == current)
                ? R.color.text_brown : R.color.text_brown_soft));
        step.setContentDescription(label + (done[index] ? ", 완료" : !loading && index == current ? ", 진행 중" : ", 대기"));
        View line = step.findViewById(R.id.stepLine);
        boolean last = index == done.length - 1;
        line.setVisibility(!last && done[index] ? View.VISIBLE : View.INVISIBLE);
        if (!last) {
            // The line joins this dot's centre to the next step's dot.
            step.post(() -> {
                int width = step.getWidth();
                FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) line.getLayoutParams();
                params.setMarginStart(width / 2 + dp(14));
                params.setMarginEnd(-(width / 2 - dp(14)));
                line.setLayoutParams(params);
            });
        }
    }

    /** Hit rate shown for each pickaxe level, as written in the preview build. */
    private String pickaxeDps(int level) {
        double dps = 1.0 + 0.2 * (Math.max(1, Math.min(3, level)) - 1);
        return String.format(Locale.KOREA, "%.1f", dps);
    }

    private void bindVerify() {
        click(R.id.btnSubmitProof, () -> dispatch(UiIntegrationContract.Event.SUBMIT_ORIGINAL_PROOF, activeSessionId));
        click(R.id.btnRefresh, this::refreshExploration);
        click(R.id.btnCancelVerify, this::requestCancel);
        click(R.id.btnVerifyMissions, () -> show(Screen.MISSIONS));
        updateVerify();
    }

    private void updateVerify() {
        boolean lookup = UiSessionPolicy.needsLookupScreen(stage, liveFieldSession);
        boolean stay = stage == UiSessionPolicy.Stage.HP_ZERO_VERIFYING;
        boolean submitting = stage == UiSessionPolicy.Stage.EVIDENCE_SUBMITTING;
        if (stay) {
            sawTaming = true;
            tamingSessionId = activeSessionId;
        }
        bottomBar.setVisibility(stay ? View.GONE : View.VISIBLE);
        visibility(R.id.waitingEggPanel, !submitting);
        visibility(R.id.progressSubmitting, submitting);
        ImageView egg = findViewById(R.id.imgWaitingEgg);
        egg.setImageResource(stay ? R.drawable.monster_mystery : lookup ? R.drawable.egg_0 : R.drawable.egg_3);
        egg.setContentDescription(stay ? "아직 정체를 알 수 없는 몬스터" : lookup ? "알" : "금이 간 알");
        if (stay) startTamingAnimation(egg);
        else stopTamingAnimation();
        setText(R.id.txtVerifyHeading, lookup ? UiSessionPolicy.lookupHeading() : UiSessionPolicy.heading(stage));
        setText(R.id.txtVerifyGuidance, lookup ? UiSessionPolicy.lookupGuidance()
                : stay && integrations == null ? "몬스터가 경계를 풀고 있어요. 이 자리에 조금 더 머물러 주세요."
                : UiSessionPolicy.guidance(stage));
        visibility(R.id.btnRefresh, integrations != null && activeSessionId != null && !stay && !submitting);
        visibility(R.id.btnSubmitProof, integrations != null &&
                UiSessionPolicy.canSubmitOriginal(stage, hasTimelyPersistedProof));
        visibility(R.id.btnCancelVerify, UiSessionPolicy.canRequestCancel(stage, knownNotStored || receiptPending));
        visibility(R.id.btnVerifyMissions, !stay || integrations == null);
        setText(R.id.btnVerifyMissions, stay ? "미리보기 끝내기" : "탐험 목록");
    }

    private String sessionToCheck() {
        if (activeSessionId != null && !UiSessionPolicy.isTerminal(stage)) return activeSessionId;
        return liveGame == null ? null : liveGame.activeSessionId;
    }

    private void refreshExploration() {
        String sessionId = screen == Screen.MISSIONS ? sessionToCheck() : activeSessionId;
        if (integrations != null && sessionId != null) {
            dispatch(UiIntegrationContract.Event.REFRESH_ORIGINAL_SESSION, sessionId);
        }
    }

    private void bindReward() {
        UiIntegrationContract.RewardSummary reward = integrations == null ? previewReward : committedReward;
        boolean canReveal = integrations == null
                ? reward != null && UiSessionPolicy.shouldDisplayReward(stage)
                : canRevealCommittedReward();
        if (!canReveal) {
            show(Screen.VERIFY);
            return;
        }
        if (integrations != null) {
            // The matching COMPLETED response supersedes pre-hatch wallet and inventory data.
            liveWallet = null;
            liveGame = null;
            liveInventory = null;
            liveCollection = null;
            hudBalanceUnits = GamePresentation.confirmedBalance(reward);
            bindGameHud();
        }
        UiIntegrationContract.ArtworkKey key = rewardArtwork(reward);
        ImageView artwork = findViewById(R.id.imgRewardMonster);
        artwork.setVisibility(key == null ? View.GONE : View.VISIBLE);
        String name = reward.displayName;
        if (name == null || name.isEmpty() || name.equals(reward.speciesId)) {
            name = rewardMonsterName(key);
        }
        if (key != null) {
            artwork.setImageResource(artworkDrawable(key, true, false));
            artwork.setContentDescription(name);
        }
        setText(R.id.txtRewardMonster, name);
        visibility(R.id.rewardRibbon, reward.newDiscovery);
        bindGradeStars(findViewById(R.id.rewardStars), reward.grade, 26);
        setText(R.id.txtRewardGrade, gradeLabel(reward.grade) + " · " + GamePresentation.elementLabel(reward.element));
        visibility(R.id.rewardGrade, reward.grade != null);
        setText(R.id.txtRewardFieldGap, "+" + formatCoins(reward.fieldGapBonusUnits));
        visibility(R.id.rewardCollectionRow, reward.collectionBonusUnits > 0);
        setText(R.id.txtRewardCollectionBonus, "+" + formatCoins(reward.collectionBonusUnits));
        String completedAt = GamePresentation.serverTime(reward.completedAt);
        visibility(R.id.txtRewardDetails, completedAt != null);
        if (completedAt != null) setText(R.id.txtRewardDetails, "보상 확정  " + completedAt);
        setText(R.id.txtRewardTotal, "+" + formatCoins(
                reward.fieldGapBonusUnits + reward.collectionBonusUnits));
        String reopen = localClock(reward.cooldownUntil);
        visibility(R.id.txtRewardCooldown, reopen != null);
        if (reopen != null) setText(R.id.txtRewardCooldown, "이 장소는 " + reopen + "부터 다시 탐험할 수 있어요.");
        click(R.id.btnRewardCollection, () -> {
            inventoryTab = false;
            show(Screen.COLLECTION);
        });
        click(R.id.btnRewardMissions, this::exploreAgain);
        if (key != null && !reward.sessionId.equals(rewardAnimatedSessionId)) {
            rewardAnimatedSessionId = reward.sessionId;
            animateRewardReveal();
        }
        startRewardAmbient();
    }

    /** Three stars for LEGEND, two for EPIC, one otherwise. */
    private void bindGradeStars(LinearLayout row, String grade, int sizeDp) {
        if (row == null) return;
        row.removeAllViews();
        int stars = gradeStars(grade);
        for (int index = 0; index < 3; index++) {
            ImageView star = new ImageView(this);
            star.setImageResource(index < stars ? R.drawable.ic_star_on : R.drawable.ic_star_off);
            star.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp));
            params.setMarginEnd(dp(2));
            row.addView(star, params);
        }
    }

    private int gradeStars(String grade) {
        String value = grade == null ? "" : grade.toUpperCase(Locale.ROOT);
        return value.equals("LEGEND") ? 3 : value.equals("EPIC") ? 2 : 1;
    }

    private String gradeLabel(String grade) {
        String value = grade == null ? "" : grade.toUpperCase(Locale.ROOT);
        return value.equals("LEGEND") ? "레전드" : value.equals("EPIC") ? "에픽" : "노말";
    }

    private int gradeTile(String grade) {
        String value = grade == null ? "" : grade.toUpperCase(Locale.ROOT);
        return value.equals("LEGEND") ? R.drawable.tile_legend
                : value.equals("EPIC") ? R.drawable.tile_epic : R.drawable.tile_normal;
    }

    /** Server time to the phone's local HH:mm. Unknown formats show nothing. */
    private String localClock(String isoTime) {
        if (isoTime == null || isoTime.isEmpty()) return null;
        try {
            java.time.ZonedDateTime local = java.time.OffsetDateTime.parse(isoTime)
                    .atZoneSameInstant(java.time.ZoneId.systemDefault());
            return local.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale.KOREA));
        } catch (RuntimeException unknownFormat) {
            return null;
        }
    }

    private UiIntegrationContract.ArtworkKey rewardArtwork(UiIntegrationContract.RewardSummary reward) {
        return UiIntegrationContract.ArtworkKey.forSpecies(reward.speciesId, reward.grade, reward.element);
    }

    private String rewardMonsterName(UiIntegrationContract.ArtworkKey key) {
        if (key == null) return "새로 만난 몬스터";
        switch (key) {
            case ICE_NORMAL: return "서리콩";
            case ICE_EPIC: return "빙화리";
            case ICE_LEGEND: return "설왕관";
            case EARTH_NORMAL: return "돌콩이";
            case EARTH_EPIC: return "이끼돌";
            case EARTH_LEGEND: return "숲의수호";
            case FIRE_NORMAL: return "불씨콩";
            case FIRE_EPIC: return "용암팡";
            case FIRE_LEGEND: return "화염왕";
            case GHOST_NORMAL: return "안개콩";
            case GHOST_EPIC: return "밤유령";
            case GHOST_LEGEND: return "별그림자";
            default: return "새로 만난 몬스터";
        }
    }

    private void exploreAgain() {
        show(Screen.MISSIONS);
    }

    private boolean debugBuild() {
        return (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    private void bindDeveloper() {
        setText(R.id.txtDeveloperState, (integrations == null ? "미리보기" : "연동 상태")
                + "\nUI 상태  " + stage
                + "\n종료 코드  " + (lastReasonCode == null ? "—" : lastReasonCode)
                + "\n완료 기록 미저장 확인  " + knownNotStored
                + "\n정시 완료 기록 보유  " + hasTimelyPersistedProof);
        visibility(R.id.btnDeveloperScenario, integrations == null);
        visibility(R.id.btnDeveloperReward, integrations == null);
        click(R.id.btnDeveloperBack, this::returnFromDeveloper);
        click(R.id.btnDeveloperScenario, () -> {
            if (!debugBuild() || integrations != null) return;
            String[] labels = new String[PREVIEW_STAGES.length];
            for (int index = 0; index < PREVIEW_STAGES.length; index++) labels[index] = PREVIEW_STAGES[index].name();
            new AlertDialog.Builder(this).setTitle("테스트 상태 적용")
                    .setItems(labels, (dialog, index) -> openPreviewStage(PREVIEW_STAGES[index])).show();
        });
        click(R.id.btnDeveloperReward, () -> {
            if (!debugBuild() || integrations != null) return;
            previewReward = new UiIntegrationContract.RewardSummary("preview-" + UUID.randomUUID(),
                    "epic-ice", "빙화리", "EPIC", "ICE", true, 25_000_000L, 5_000_000L, 0L, null, null);
            openPreviewStage(UiSessionPolicy.Stage.COMPLETED);
        });
    }

    private void returnFromDeveloper() {
        if (integrations != null && (developerSawSession || isSessionScreen(developerReturn))) showSessionScreen();
        else show(developerReturn);
        developerSawSession = false;
    }

    private boolean isSessionScreen(Screen value) {
        return value == Screen.GPS || value == Screen.MINING || value == Screen.VERIFY
                || value == Screen.REWARD || value == Screen.ENDED;
    }

    private void openPreviewStage(UiSessionPolicy.Stage next) {
        stage = next;
        if (next != UiSessionPolicy.Stage.COMPLETED) previewReward = null;
        receiptPending = false;
        knownNotStored = UiSessionPolicy.canRequestCancel(next, true);
        hasTimelyPersistedProof = next == UiSessionPolicy.Stage.SUBMISSION_GRACE
                || next == UiSessionPolicy.Stage.SUBMISSION_UNCONFIRMED;
        lastReasonCode = next == UiSessionPolicy.Stage.EXPIRED ? "SUBMISSION_DEADLINE_EXPIRED"
                : next == UiSessionPolicy.Stage.CANCELLED ? "USER_CANCELLED"
                : next == UiSessionPolicy.Stage.FAILED ? "OBSERVATION_EVIDENCE_INCOMPLETE" : null;
        if (next == UiSessionPolicy.Stage.COMPLETED) show(Screen.REWARD);
        else if (UiSessionPolicy.isTerminal(next)) show(Screen.ENDED);
        else if (next == UiSessionPolicy.Stage.GPS_PENDING || next == UiSessionPolicy.Stage.ACTIVE) {
            if (selectedPlace == null) selectedPlace = "도서관 뒤편";
            resetMiningDisplay();
            sawTaming = false;
            show(next == UiSessionPolicy.Stage.GPS_PENDING ? Screen.GPS : Screen.MINING);
        } else show(Screen.VERIFY);
    }

    private void bindCollection() {
        click(R.id.btnCollectionTab, () -> { inventoryTab = false; updateCollectionTabs(); populateCollection(); });
        click(R.id.btnInventoryTab, () -> { inventoryTab = true; updateCollectionTabs(); populateCollection(); });
        updateCollectionTabs();
        populateCollection();
    }

    private void updateCollectionTabs() {
        View collection = findViewById(R.id.btnCollectionTab);
        View inventory = findViewById(R.id.btnInventoryTab);
        if (collection != null) collection.setSelected(!inventoryTab);
        if (inventory != null) inventory.setSelected(inventoryTab);
    }

    /** Section titles, legend and the hidden row depend on which tab is open. */
    private void bindCollectionSections(int ownedCount, int capacity, int reservedCount) {
        setText(R.id.txtCollectionSection, inventoryTab ? "보유 몬스터" : "기본 몬스터");
        visibility(R.id.collectionLegend, !inventoryTab);
        visibility(R.id.txtInventoryNote, inventoryTab);
        if (inventoryTab) {
            setText(R.id.txtInventoryNote, "최대 " + capacity + "마리까지 보관할 수 있어요."
                    + (reservedCount > 0 ? " 진행 중인 탐험에 보관함 자리 " + reservedCount + "개가 예약되어 있어요." : "")
                    + " 몬스터를 누르면 보내 줄 수 있어요.");
        }
        if (ownedCount >= 0) setText(R.id.btnInventoryTab, "보관함 " + ownedCount);
        visibility(R.id.txtHiddenSection, false);
        visibility(R.id.gridHidden, false);
    }

    private void populateCollection() {
        GridLayout grid = findViewById(R.id.gridCollection);
        GridLayout hidden = findViewById(R.id.gridHidden);
        if (grid == null) return;
        grid.removeAllViews();
        if (hidden != null) hidden.removeAllViews();
        if (integrations != null) {
            int owned = liveInventory != null ? liveInventory.instances.size() : liveGame != null ? liveGame.ownedCount : -1;
            bindCollectionSections(owned, liveInventory != null ? liveInventory.capacity : 20,
                    liveInventory != null ? liveInventory.reservedCount : 0);
            if (liveCollection != null) {
                int discovered = 0;
                for (UiIntegrationContract.CollectionSlot slot : liveCollection.slots) {
                    if (slot.discovered) discovered++;
                }
                setText(R.id.txtCollectionCount, discovered + " / " + liveCollection.slots.size());
            } else {
                setText(R.id.txtCollectionCount, "—");
            }
            if (inventoryTab) {
                if (liveInventory == null) {
                    showSurfaceState(UiIntegrationContract.Surface.INVENTORY,
                            UiIntegrationContract.LoadState.LOADING, "보관함을 여는 중이에요.");
                    dispatch(UiIntegrationContract.Event.LOAD_INVENTORY, "");
                    return;
                }
                if (liveInventory.instances.isEmpty()) {
                    hideSurfaceState(null);
                    TextView empty = new TextView(this);
                    empty.setTextAppearance(R.style.WoodBody);
                    empty.setPadding(dp(12), dp(12), dp(12), dp(12));
                    empty.setText("보유 중인 몬스터가 없습니다.");
                    GridLayout.LayoutParams cell = new GridLayout.LayoutParams();
                    cell.columnSpec = GridLayout.spec(0, grid.getColumnCount());
                    grid.addView(empty, cell);
                    return;
                }
                hideSurfaceState(UiIntegrationContract.Surface.INVENTORY);
                for (UiIntegrationContract.MonsterInstance instance : liveInventory.instances) {
                    int art = artworkDrawable(instance.artworkKey, true, false);
                    addCollectionCell(grid, gradeTile(instance.grade), art, instance.displayName, null,
                            instance.displayName + ", " + gradeLabel(instance.grade)
                                    + (instance.reserved ? ", 탐험 중" : ""),
                            () -> openLiveInstance(instance));
                }
            } else {
                if (liveCollection == null) {
                    showSurfaceState(UiIntegrationContract.Surface.COLLECTION,
                            UiIntegrationContract.LoadState.LOADING, "도감을 여는 중이에요.");
                    dispatch(UiIntegrationContract.Event.LOAD_COLLECTION, "");
                    return;
                }
                hideSurfaceState(UiIntegrationContract.Surface.COLLECTION);
                for (UiIntegrationContract.CollectionSlot slot : liveCollection.slots) {
                    boolean hiddenGhost = !slot.discovered && slot.artworkKey != null &&
                            slot.artworkKey.name().startsWith("GHOST");
                    int art = artworkDrawable(slot.artworkKey, slot.discovered, hiddenGhost);
                    if (hiddenGhost && hidden != null) {
                        addCollectionCell(hidden, R.drawable.tile_hidden, art, "???", null,
                                "숨겨진 몬스터", () -> openLiveCollectionSlot(slot));
                        visibility(R.id.txtHiddenSection, true);
                        visibility(R.id.gridHidden, true);
                        continue;
                    }
                    String name = slot.discovered ? slot.displayName : "???";
                    addCollectionCell(grid, slot.discovered ? gradeTile(slot.grade) : R.drawable.tile_hidden, art, name,
                            slot.discovered && slot.ownedCount > 0 ? "×" + slot.ownedCount : null,
                            slot.discovered ? name + ", " + gradeLabel(slot.grade) + ", 보유 " + slot.ownedCount
                                    : "아직 발견하지 못한 몬스터",
                            () -> openLiveCollectionSlot(slot));
                }
            }
            return;
        }
        // Preview fixtures: same cells as live data, clearly not from the server.
        bindCollectionSections(3, 20, 0);
        setText(R.id.txtCollectionCount, "2 / 12");
        if (inventoryTab) {
            int[] art = {R.drawable.monster_ice_epic, R.drawable.monster_earth_normal, R.drawable.monster_fire_normal};
            String[] names = {"빙화리", "돌콩이", "불씨콩"};
            String[] grades = {"EPIC", "NORMAL", "NORMAL"};
            for (int i = 0; i < art.length; i++) {
                final int item = i;
                addCollectionCell(grid, gradeTile(grades[i]), art[i], names[i], null,
                        names[i] + ", " + gradeLabel(grades[i]), () -> openMonsterDetails(item));
            }
            return;
        }
        int[] art = {
                R.drawable.silhouette_ice_normal, R.drawable.monster_ice_epic,
                R.drawable.silhouette_ice_legend, R.drawable.monster_earth_normal,
                R.drawable.silhouette_earth_epic, R.drawable.silhouette_earth_legend,
                R.drawable.silhouette_fire_normal, R.drawable.silhouette_fire_epic,
                R.drawable.silhouette_fire_legend
        };
        for (int i = 0; i < art.length; i++) {
            final int item = i;
            boolean found = i == 1 || i == 3;
            String name = i == 1 ? "빙화리" : i == 3 ? "돌콩이" : "???";
            addCollectionCell(grid, i == 1 ? R.drawable.tile_epic : i == 3 ? R.drawable.tile_normal : R.drawable.tile_hidden,
                    art[i], name, i == 1 ? "×1" : null,
                    found ? name : "아직 발견하지 못한 몬스터", () -> openMonsterDetails(item));
        }
        visibility(R.id.txtHiddenSection, true);
        visibility(R.id.gridHidden, true);
        for (int i = 0; i < 3; i++) {
            addCollectionCell(hidden, R.drawable.tile_hidden, R.drawable.ghost_unknown, "???", null,
                    "숨겨진 몬스터", () -> msg("캠퍼스에서 이 몬스터를 찾아보세요."));
        }
    }

    private void openMonsterDetails(int i) {
        if (!inventoryTab && i != 1 && i != 3) {
            msg("캠퍼스에서 이 몬스터를 찾아보세요.");
            return;
        }
        String name = inventoryTab ? new String[]{"빙화리", "돌콩이", "불씨콩"}[i] :
                (i == 1 ? "빙화리" : "돌콩이");
        boolean epic = name.equals("빙화리");
        int art = name.equals("빙화리") ? R.drawable.monster_ice_epic
                : name.equals("돌콩이") ? R.drawable.monster_earth_normal : R.drawable.monster_fire_normal;
        WoodDialog dialog = WoodDialog.with(this)
                .title(inventoryTab ? "보관함 몬스터" : "몬스터 도감")
                .art(art, epic ? R.drawable.tile_epic : R.drawable.tile_normal, true, name)
                .name(name)
                .grade(epic ? 2 : 1, epic ? "에픽" : "노말")
                .info("시간당 코인", epic ? "108" : "36")
                .note("미리보기 화면이에요.");
        if (inventoryTab) {
            dialog.button("닫기", WoodDialog.Tone.CREAM, null)
                    .button("보내 주기", WoodDialog.Tone.RED, () -> msg("미리보기에서는 보내 줄 수 없어요."));
        } else {
            dialog.button("확인", WoodDialog.Tone.BLUE, null);
        }
        dialog.show();
    }

    /** One monster cell: a grade tile with the art, an optional count badge and the name. */
    private void addCollectionCell(GridLayout grid, int tile, int drawable, String title,
                                   String badge, String description, Runnable action) {
        FrameLayout cell = new FrameLayout(this);
        cell.setBackgroundResource(tile);
        cell.setContentDescription(description);
        cell.setFocusable(true);
        cell.setClickable(true);
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
        lp.width = 0;
        lp.height = dp(104);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        grid.addView(cell, lp);

        ImageView picture = new ImageView(this);
        picture.setScaleType(ImageView.ScaleType.FIT_CENTER);
        picture.setImageResource(drawable);
        picture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams pictureParams = new FrameLayout.LayoutParams(dp(64), dp(64),
                android.view.Gravity.CENTER_HORIZONTAL | android.view.Gravity.TOP);
        pictureParams.topMargin = dp(8);
        cell.addView(picture, pictureParams);

        OutlineTextView name = new OutlineTextView(this, R.style.WoodTitle_Small);
        name.setTextSize(15);
        name.setText(title);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setGravity(android.view.Gravity.CENTER);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams nameParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM);
        nameParams.bottomMargin = dp(8);
        nameParams.leftMargin = nameParams.rightMargin = dp(4);
        cell.addView(name, nameParams);

        if (badge != null) {
            OutlineTextView count = new OutlineTextView(this, R.style.WoodTitle_GoldSmall);
            count.setTextSize(15);
            count.setText(badge);
            count.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout.LayoutParams countParams = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.TOP | android.view.Gravity.END);
            countParams.topMargin = dp(6);
            countParams.rightMargin = dp(8);
            cell.addView(count, countParams);
        }
        cell.setOnClickListener(v -> action.run());
    }

    private void openLiveCollectionSlot(UiIntegrationContract.CollectionSlot slot) {
        if (!slot.discovered) {
            msg("캠퍼스에서 이 몬스터를 찾아보세요.");
            return;
        }
        WoodDialog.with(this)
                .title("몬스터 도감")
                .art(artworkDrawable(slot.artworkKey, true, false), gradeTile(slot.grade), true, slot.displayName)
                .name(slot.displayName)
                .grade(gradeStars(slot.grade), gradeLabel(slot.grade) + " · " + GamePresentation.elementLabel(slot.element))
                .info("현재 보유", slot.ownedCount + "마리")
                .message("시간당 " + productionPerHour(slot.productionRateUnitsPerMs) + " 코인을 만들어요.")
                .note("발견 기록은 보유량이 0이어도 남아요.")
                .button("확인", WoodDialog.Tone.BLUE, null)
                .show();
    }

    private void openLiveInstance(UiIntegrationContract.MonsterInstance instance) {
        WoodDialog dialog = WoodDialog.with(this)
                .title("보관함 몬스터")
                .art(artworkDrawable(instance.artworkKey, true, false), gradeTile(instance.grade), true,
                        instance.displayName)
                .name(instance.displayName)
                .grade(gradeStars(instance.grade), gradeLabel(instance.grade) + " · "
                        + GamePresentation.elementLabel(instance.element))
                .info("시간당 코인", productionPerHour(instance.productionRateUnitsPerMs))
                .note(instance.reserved ? "이 몬스터는 탐험이 끝나면 보낼 수 있어요." : null)
                .button("닫기", WoodDialog.Tone.CREAM, null);
        if (!instance.reserved && !releasePending) {
            dialog.button("보내 주기", WoodDialog.Tone.RED, () -> confirmLiveRelease(instance));
        }
        dialog.show();
    }

    private void confirmLiveRelease(UiIntegrationContract.MonsterInstance instance) {
        WoodDialog.with(this)
                .title("몬스터 보내 주기")
                .art(artworkDrawable(instance.artworkKey, true, false), gradeTile(instance.grade), false, null)
                .message(instance.displayName + "을 보내 줄까요? 도감에서는 계속 볼 수 있어요.")
                .button("취소", WoodDialog.Tone.CREAM, null)
                .button("보내 주기", WoodDialog.Tone.RED, () -> {
                    if (releasePending) return;
                    releasePending = true;
                    dispatch(UiIntegrationContract.Event.RELEASE_INSTANCE, instance.instanceId);
                })
                .show();
    }

    private String productionPerHour(long unitsPerMs) {
        return String.valueOf(Math.round(CoinFormat.hourlyProduction(unitsPerMs)));
    }

    private int artworkDrawable(UiIntegrationContract.ArtworkKey key,
                                boolean discovered, boolean hiddenGhost) {
        if (hiddenGhost || key == null || key == UiIntegrationContract.ArtworkKey.GHOST_UNKNOWN) {
            return R.drawable.ghost_unknown;
        }
        if (!discovered) {
            switch (key) {
                case ICE_NORMAL: return R.drawable.silhouette_ice_normal;
                case ICE_EPIC: return R.drawable.silhouette_ice_epic;
                case ICE_LEGEND: return R.drawable.silhouette_ice_legend;
                case EARTH_NORMAL: return R.drawable.silhouette_earth_normal;
                case EARTH_EPIC: return R.drawable.silhouette_earth_epic;
                case EARTH_LEGEND: return R.drawable.silhouette_earth_legend;
                case FIRE_NORMAL: return R.drawable.silhouette_fire_normal;
                case FIRE_EPIC: return R.drawable.silhouette_fire_epic;
                case FIRE_LEGEND: return R.drawable.silhouette_fire_legend;
                default: return R.drawable.ghost_unknown;
            }
        }
        switch (key) {
            case ICE_NORMAL: return R.drawable.monster_ice_normal;
            case ICE_EPIC: return R.drawable.monster_ice_epic;
            case ICE_LEGEND: return R.drawable.monster_ice_legend;
            case EARTH_NORMAL: return R.drawable.monster_earth_normal;
            case EARTH_EPIC: return R.drawable.monster_earth_epic;
            case EARTH_LEGEND: return R.drawable.monster_earth_legend;
            case FIRE_NORMAL: return R.drawable.monster_fire_normal;
            case FIRE_EPIC: return R.drawable.monster_fire_epic;
            case FIRE_LEGEND: return R.drawable.monster_fire_legend;
            case GHOST_NORMAL: return R.drawable.monster_ghost_normal;
            case GHOST_EPIC: return R.drawable.monster_ghost_epic;
            case GHOST_LEGEND: return R.drawable.monster_ghost_legend;
            default: return R.drawable.ghost_unknown;
        }
    }

    private void bindShop() {
        Button settle = findViewById(R.id.btnSettle);
        Button upgrade = findViewById(R.id.btnUpgrade);
        ImageView pickaxe = findViewById(R.id.imgShopPickaxe);
        boolean preview = integrations == null;
        setText(R.id.txtShopBalance, preview ? "1,200" : liveWallet == null
                ? "…" : formatWholeCoinBalance(liveWallet.balanceUnits));
        setText(R.id.txtShopPending, preview ? "받을 수 있는 코인 약 73개" : liveWallet == null
                ? "받을 수 있는 코인 확인 중" : "받을 수 있는 코인 약 "
                + formatCoins(liveWallet.estimatedPendingUnits) + "개");
        String settledAt = preview || liveWallet == null ? null : localClock(liveWallet.lastSettledAt);
        visibility(R.id.txtShopSettledAt, settledAt != null);
        if (settledAt != null) setText(R.id.txtShopSettledAt, "마지막으로 받은 시각 " + settledAt);
        setText(R.id.txtShopSettlement, "생산 코인은 최대 8시간까지 쌓여요.");

        int level = preview ? 2 : livePickaxe == null ? 0 : livePickaxe.level;
        setText(R.id.txtShopPickaxe, level == 0 ? "곡괭이 불러오는 중" : "곡괭이 Lv." + level);
        setText(R.id.txtShopEffect, level == 0 ? "" : "초당 " + pickaxeDps(level) + "씩 알을 깨요");
        if (level > 0) pickaxe.setImageResource(pickaxeDrawable(level));
        bindPickaxeStep(R.id.shopStep1, 1, level);
        bindPickaxeStep(R.id.shopStep2, 2, level);
        bindPickaxeStep(R.id.shopStep3, 3, level);

        Long cost = preview ? Long.valueOf(12_000L * 100_000L) : livePickaxe == null ? null : livePickaxe.nextUpgradeCostUnits;
        boolean maxLevel = !preview && livePickaxe != null && livePickaxe.nextUpgradeCostUnits == null;
        setText(R.id.txtShopNext, preview ? "12,000" : livePickaxe == null ? "…"
                : maxLevel ? "최고 단계" : formatCoins(cost));
        visibility(R.id.imgShopNextCoin, !maxLevel);
        long shortfall = !preview && liveWallet != null && cost != null ? cost - liveWallet.balanceUnits : 0L;
        visibility(R.id.txtShopShortfall, shortfall > 0);
        if (shortfall > 0) setText(R.id.txtShopShortfall, "코인이 " + formatCoins(shortfall) + " 더 필요해요.");

        boolean shopBusy = settlementPending || upgradePending;
        settle.setEnabled(!preview && liveWallet != null && !shopBusy);
        upgrade.setEnabled(!preview && liveWallet != null && livePickaxe != null
                && livePickaxe.nextUpgradeCostUnits != null && !shopBusy);
        settle.setText(settlementPending ? "받는 중…" : "코인 받기");
        upgrade.setText(upgradePending ? "강화 중…" : maxLevel ? "최고 단계예요" : "곡괭이 강화");
        click(R.id.btnSettle, () -> {
            settlementPending = true;
            bindShop();
            dispatch(UiIntegrationContract.Event.SETTLE_PRODUCTION, "");
        });
        click(R.id.btnUpgrade, () -> {
            upgradePending = true;
            bindShop();
            dispatch(UiIntegrationContract.Event.UPGRADE_PICKAXE, String.valueOf(livePickaxe.level + 1));
        });
    }

    /** One card of the Lv.1 → Lv.3 path; the owned level is highlighted. */
    private void bindPickaxeStep(int id, int stepLevel, int ownedLevel) {
        View step = findViewById(id);
        if (step == null) return;
        boolean current = stepLevel == ownedLevel;
        step.setBackgroundResource(current ? R.drawable.step_card_current : R.drawable.step_card);
        step.setAlpha(ownedLevel > 0 && stepLevel < ownedLevel ? .7f : 1f);
        ((ImageView) step.findViewById(R.id.stepPickaxe)).setImageResource(pickaxeDrawable(stepLevel));
        ((TextView) step.findViewById(R.id.stepLevel)).setText("Lv." + stepLevel);
        ((TextView) step.findViewById(R.id.stepDps)).setText(pickaxeDps(stepLevel));
        step.setContentDescription("곡괭이 Lv." + stepLevel + ", 초당 " + pickaxeDps(stepLevel)
                + (current ? ", 지금 쓰는 곡괭이" : ""));
    }

    private void loadShop() {
        dispatch(UiIntegrationContract.Event.LOAD_WALLET, "");
        dispatch(UiIntegrationContract.Event.LOAD_PICKAXE, "");
    }

    private void bindEnded() {
        boolean escaped = UiSessionPolicy.shouldShowEscape(stage, sawTaming);
        setText(R.id.txtEndedHeading, escaped ? "몬스터가 달아났어요" : UiSessionPolicy.heading(stage));
        ImageView image = findViewById(R.id.imgEndedMonster);
        if (escaped && image.getTag() == null) {
            image.setTag("escaped");
            image.setImageResource(R.drawable.monster_mystery);
            escapeAnimation = new AnimatorSet();
            escapeAnimation.playTogether(
                    ObjectAnimator.ofFloat(image, View.TRANSLATION_X, 0f, dp(120)),
                    ObjectAnimator.ofFloat(image, View.TRANSLATION_Y, 0f, -dp(12), 0f, -dp(20)),
                    ObjectAnimator.ofFloat(image, View.ALPHA, 1f, 1f, 0f));
            escapeAnimation.setDuration(1000L);
            escapeAnimation.start();
        }
        setText(R.id.txtEndedGuidance, UiSessionPolicy.endedGuidance(stage, lastReasonCode));
        visibility(R.id.btnEndedRefresh, integrations != null && activeSessionId != null);
        click(R.id.btnEndedRefresh, this::refreshExploration);
        click(R.id.btnEndedMissions, this::exploreAgain);
    }

    private void showSurfaceState(UiIntegrationContract.Surface surface,
                                  UiIntegrationContract.LoadState loadState, String message) {
        if (stateOverlay == null) return;
        overlaySurface = surface;
        stateOverlay.setVisibility(View.VISIBLE);
        ImageView icon = findViewById(R.id.imgStateIcon);
        ProgressBar progress = findViewById(R.id.progressState);
        Button retry = findViewById(R.id.btnStateRetry);
        boolean loading = loadState == UiIntegrationContract.LoadState.LOADING;
        if (progress != null) progress.setVisibility(loading ? View.VISIBLE : View.GONE);
        if (retry != null) retry.setVisibility(loadState == UiIntegrationContract.LoadState.ERROR ?
                View.VISIBLE : View.GONE);
        if (icon != null) {
            icon.setImageResource(loadState == UiIntegrationContract.LoadState.ERROR ?
                    R.drawable.icon_failure : loadState == UiIntegrationContract.LoadState.EMPTY ?
                    R.drawable.icon_collection : R.drawable.icon_loading);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        setText(R.id.txtStateTitle, loading ? "데이터를 불러오는 중" :
                loadState == UiIntegrationContract.LoadState.EMPTY ? "표시할 내용이 없습니다" :
                        "데이터를 불러오지 못했습니다");
        setText(R.id.txtStateMessage, message != null ? message : loading ? "잠시만 기다려 주세요."
                : loadState == UiIntegrationContract.LoadState.EMPTY ? "새 소식이 생기면 여기에 보여 드릴게요."
                : "잠시 후 다시 시도해 주세요.");
    }

    private void hideSurfaceState(UiIntegrationContract.Surface surface) {
        if (stateOverlay == null) return;
        if (surface == null || overlaySurface == surface) {
            stateOverlay.setVisibility(View.GONE);
            overlaySurface = null;
        }
    }

    private boolean surfaceMatchesScreen(UiIntegrationContract.Surface surface) {
        switch (surface) {
            case MISSIONS: return screen == Screen.MISSIONS;
            case MISSION_DETAIL: return screen == Screen.DETAIL;
            case SESSION: return screen == Screen.GPS || screen == Screen.MINING ||
                    screen == Screen.VERIFY || screen == Screen.ENDED || screen == Screen.REWARD;
            case COLLECTION: return screen == Screen.COLLECTION && !inventoryTab;
            case INVENTORY: return screen == Screen.COLLECTION && inventoryTab;
            case WALLET:
            case PICKAXE: return screen == Screen.SHOP;
            default: return false;
        }
    }

    private void retryVisibleSurface() {
        if (integrations == null || overlaySurface == null) return;
        switch (overlaySurface) {
            case MISSIONS:
                dispatch(UiIntegrationContract.Event.LOAD_GAME, "");
                dispatch(explorationTab == ExplorationTab.MANUAL ? UiIntegrationContract.Event.LOAD_MANUAL :
                        UiIntegrationContract.Event.LOAD_RECOMMENDED, "");
                break;
            case MISSION_DETAIL:
                dispatch(UiIntegrationContract.Event.LOAD_MISSION_DETAIL, selectedSensor);
                break;
            case SESSION:
                dispatch(UiIntegrationContract.Event.REFRESH_ORIGINAL_SESSION,
                        activeSessionId == null ? "" : activeSessionId);
                break;
            case COLLECTION:
                dispatch(UiIntegrationContract.Event.LOAD_COLLECTION, "");
                break;
            case INVENTORY:
                dispatch(UiIntegrationContract.Event.LOAD_INVENTORY, "");
                break;
            case WALLET:
            case PICKAXE:
                loadShop();
                break;
        }
    }

    private void updateBottomNavigation(Screen selected) {
        styleNavigationTab(R.id.navMissions, R.id.imgNavMissions,
                selected == Screen.MISSIONS || selected == Screen.DETAIL);
        styleNavigationTab(R.id.navCollection, R.id.imgNavCollection, selected == Screen.COLLECTION);
        styleNavigationTab(R.id.navShop, R.id.imgNavShop, selected == Screen.SHOP);
    }

    /** The selected tab is the raised cream tab; the others stay lower on the wood bar. */
    private void styleNavigationTab(int tabId, int iconId, boolean selected) {
        View tab = findViewById(tabId);
        if (tab == null) return;
        tab.setSelected(selected);
        tab.setBackgroundResource(selected ? R.drawable.nav_tab_selected : R.drawable.nav_tab);
        android.view.ViewGroup.LayoutParams params = tab.getLayoutParams();
        params.height = dp(selected ? 84 : 74);
        tab.setLayoutParams(params);
        View icon = findViewById(iconId);
        if (icon != null) {
            android.view.ViewGroup.LayoutParams iconParams = icon.getLayoutParams();
            iconParams.width = iconParams.height = dp(selected ? 46 : 40);
            icon.setLayoutParams(iconParams);
        }
    }

    /** Core has already qualified and throttled this cue. No HP or GPS decision here. */
    public void applyCoreStrikeCue() {
        runOnUiThread(() -> {
            if (presentationVisible && screen == Screen.MINING && stage == UiSessionPolicy.Stage.ACTIVE) animateEggImpact(0);
        });
    }

    private void startTamingAnimation(View image) {
        if (!presentationVisible || tamingAnimation != null) return;
        ObjectAnimator bob = ObjectAnimator.ofFloat(image, View.TRANSLATION_Y, 0f, -dp(12), 0f);
        ObjectAnimator sway = ObjectAnimator.ofFloat(image, View.ROTATION, -4f, 4f, -4f);
        bob.setRepeatCount(ValueAnimator.INFINITE);
        sway.setRepeatCount(ValueAnimator.INFINITE);
        tamingAnimation = new AnimatorSet();
        tamingAnimation.playTogether(bob, sway);
        tamingAnimation.setDuration(1400L);
        tamingAnimation.start();
    }

    private void stopTamingAnimation() {
        if (tamingAnimation != null) tamingAnimation.cancel();
        tamingAnimation = null;
        View image = findViewById(R.id.imgWaitingEgg);
        if (image != null) {
            image.setTranslationY(0f);
            image.setRotation(0f);
        }
    }

    private void stopPresentationAnimations() {
        stopTamingAnimation();
        if (escapeAnimation != null) escapeAnimation.end();
        escapeAnimation = null;
        if (impactAnimation != null) impactAnimation.cancel();
        impactAnimation = null;
        View egg = findViewById(R.id.imgEgg);
        if (egg != null) {
            egg.setTranslationX(0f);
            egg.setScaleX(1f);
            egg.setScaleY(1f);
        }
        View pickaxe = findViewById(R.id.imgMiningPickaxe);
        if (pickaxe != null) {
            pickaxe.setRotation(PICKAXE_REST_ROTATION);
            pickaxe.setTranslationX(0f);
            pickaxe.setTranslationY(0f);
        }
        View burst = findViewById(R.id.imgMiningBurst);
        if (burst != null) burst.setAlpha(0f);
        View damage = findViewById(R.id.txtMiningDamage);
        if (damage != null) damage.setAlpha(0f);
        if (rewardAnimation != null) rewardAnimation.cancel();
        rewardAnimation = null;
    }

    /** Cosmetic hit: pickaxe swing, egg shake, a burst and the HP that Core already removed. */
    private void animateEggImpact(int damage) {
        ImageView egg = findViewById(R.id.imgEgg);
        if (egg == null) return;
        if (impactAnimation != null) impactAnimation.cancel();
        View pickaxe = findViewById(R.id.imgMiningPickaxe);
        if (pickaxe == null) return;
        egg.setTranslationX(0f);
        egg.setScaleX(1f);
        egg.setScaleY(1f);
        // The tool rests beside the egg; its head moves into the shell before it shakes.
        ObjectAnimator left = ObjectAnimator.ofFloat(egg, View.TRANSLATION_X, 0f, -dp(6), dp(6), 0f);
        ObjectAnimator scaleX = ObjectAnimator.ofFloat(egg, View.SCALE_X, 1f, .94f, 1f);
        ObjectAnimator scaleY = ObjectAnimator.ofFloat(egg, View.SCALE_Y, 1f, .94f, 1f);
        AnimatorSet shake = new AnimatorSet();
        shake.playTogether(left, scaleX, scaleY);
        shake.setStartDelay(110L);
        shake.setDuration(150L);
        AnimatorSet swing = new AnimatorSet();
        swing.playTogether(
                ObjectAnimator.ofFloat(pickaxe, View.ROTATION, PICKAXE_REST_ROTATION,
                        PICKAXE_REST_ROTATION - 22f, PICKAXE_REST_ROTATION),
                ObjectAnimator.ofFloat(pickaxe, View.TRANSLATION_X, 0f, -dp(36), 0f),
                ObjectAnimator.ofFloat(pickaxe, View.TRANSLATION_Y, 0f, dp(12), 0f));
        swing.setDuration(260L);
        impactAnimation = new AnimatorSet();
        AnimatorSet.Builder play = impactAnimation.play(swing).with(shake);
        View burst = findViewById(R.id.imgMiningBurst);
        if (burst != null) {
            burst.setScaleX(.6f);
            burst.setScaleY(.6f);
            AnimatorSet flash = new AnimatorSet();
            flash.playTogether(ObjectAnimator.ofFloat(burst, View.ALPHA, 0f, 1f, 0f),
                    ObjectAnimator.ofFloat(burst, View.SCALE_X, .6f, 1.1f),
                    ObjectAnimator.ofFloat(burst, View.SCALE_Y, .6f, 1.1f));
            flash.setStartDelay(110L);
            flash.setDuration(320L);
            play.with(flash);
        }
        TextView damageText = findViewById(R.id.txtMiningDamage);
        if (damageText != null && damage > 0) {
            damageText.setText("-" + damage);
            AnimatorSet rise = new AnimatorSet();
            rise.playTogether(ObjectAnimator.ofFloat(damageText, View.ALPHA, 0f, 1f, 1f, 0f),
                    ObjectAnimator.ofFloat(damageText, View.TRANSLATION_Y, 0f, -dp(34)));
            rise.setStartDelay(130L);
            rise.setDuration(700L);
            play.with(rise);
        }
        impactAnimation.start();
    }

    private void animateRewardReveal() {
        ImageView image = findViewById(R.id.imgRewardMonster);
        if (image == null || image.getVisibility() != View.VISIBLE) return;
        image.setAlpha(0f);
        image.setScaleX(.55f);
        image.setScaleY(.55f);
        AnimatorSet set = new AnimatorSet();
        set.playTogether(ObjectAnimator.ofFloat(image, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(image, View.SCALE_X, .55f, 1.08f, 1f),
                ObjectAnimator.ofFloat(image, View.SCALE_Y, .55f, 1.08f, 1f));
        set.setDuration(620L);
        set.start();
    }

    /** Slow light rays and twinkling sparkles behind the reward. Purely decorative. */
    private void startRewardAmbient() {
        if (!presentationVisible || rewardAnimation != null) return;
        View rays = findViewById(R.id.imgRewardRays);
        if (rays == null) return;
        ObjectAnimator spin = ObjectAnimator.ofFloat(rays, View.ROTATION, 0f, 360f);
        spin.setDuration(24_000L);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new android.view.animation.LinearInterpolator());
        rewardAnimation = new AnimatorSet();
        AnimatorSet.Builder play = rewardAnimation.play(spin);
        int[] sparkles = {R.id.imgRewardSparkle1, R.id.imgRewardSparkle2, R.id.imgRewardSparkle3};
        for (int index = 0; index < sparkles.length; index++) {
            View sparkle = findViewById(sparkles[index]);
            if (sparkle == null) continue;
            ObjectAnimator twinkle = ObjectAnimator.ofFloat(sparkle, View.ALPHA, .25f, 1f, .25f);
            twinkle.setDuration(1400L + index * 300L);
            twinkle.setStartDelay(index * 250L);
            twinkle.setRepeatCount(ValueAnimator.INFINITE);
            play.with(twinkle);
        }
        rewardAnimation.start();
    }

    private int pickaxeDrawable(int level) {
        return level >= 3 ? R.drawable.pickaxe_3 : level == 2 ?
                R.drawable.pickaxe_2 : R.drawable.pickaxe_1;
    }

    private String mutationErrorMessage(String code) {
        if ("INSUFFICIENT_BALANCE".equals(code)) return "코인이 부족해요.";
        if ("PREVIOUS_UPGRADE_CHECKED".equals(code)) return "이전 강화 결과를 확인했어요. 현재 단계를 확인해 주세요.";
        if ("LEVEL_CONFLICT".equals(code)) return "현재 곡괭이를 다시 확인해 주세요.";
        if ("MAX_LEVEL".equals(code)) return "이미 최고 단계입니다.";
        if ("OUTCOME_UNKNOWN".equals(code)) return "결과를 확인하지 못했어요. 같은 동작을 다시 시도해 주세요.";
        if ("MONSTER_ALREADY_RELEASED".equals(code)) return "이미 보내 준 몬스터예요.";
        if ("MONSTER_NOT_FOUND".equals(code)) return "보유 중인 몬스터를 찾지 못했어요.";
        if ("INSTANCE_RESERVED".equals(code)) return "이 몬스터는 탐험이 끝나면 보낼 수 있어요.";
        return "완료하지 못했어요. 잠시 후 다시 시도해 주세요.";
    }

    private void requestCancel() {
        if (!UiSessionPolicy.canRequestCancel(stage, knownNotStored || receiptPending)) {
            msg("탐험 결과를 확인할 때까지 기다려 주세요.");
            return;
        }
        WoodDialog.with(this).title("탐험을 그만둘까요?")
                .art(R.drawable.egg_3, R.drawable.tile_normal, false, null)
                .message("지금 그만두면 이 알을 부화시킬 수 없어요.")
                .button("계속하기", WoodDialog.Tone.BLUE, null)
                .button("그만두기", WoodDialog.Tone.RED, () -> {
                    if (integrations != null) {
                        dispatch(UiIntegrationContract.Event.CANCEL_ORIGINAL_SESSION, activeSessionId);
                    } else {
                        knownNotStored = false;
                        receiptPending = false;
                        stage = UiSessionPolicy.Stage.CANCELLED;
                        lastReasonCode = "USER_CANCELLED";
                        show(Screen.ENDED);
                    }
                }).show();
    }

    private void click(int id, Runnable callback) {
        View view = findViewById(id);
        if (view != null) view.setOnClickListener(v -> callback.run());
    }

    private void setText(int id, String value) {
        TextView text = findViewById(id);
        if (text != null) text.setText(value);
    }

    private void visibility(int id, boolean visible) {
        View v = findViewById(id);
        if (v != null) v.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void msg(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }
    private int dp(float dp) { return (int)(dp * getResources().getDisplayMetrics().density + .5f); }

    @Override public void onBackPressed() {
        if (screen == Screen.GPS || screen == Screen.MINING ||
                (integrations != null && screen == Screen.VERIFY && stage == UiSessionPolicy.Stage.HP_ZERO_VERIFYING)) {
            requestCancel();
            return;
        }
        if (screen == Screen.DEVELOPER) { returnFromDeveloper(); return; }
        if (screen == Screen.DETAIL) { show(Screen.MISSIONS); return; }
        if (screen != Screen.MISSIONS) { show(Screen.MISSIONS); return; }
        super.onBackPressed();
    }
}
