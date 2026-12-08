import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  ActivityIndicator,
  Alert,
  AppState,
  BackHandler,
  KeyboardAvoidingView,
  Modal,
  Pressable,
  ScrollView,
  StatusBar,
  StyleSheet,
  Switch,
  Text,
  ToastAndroid,
  useColorScheme,
  View,
} from "react-native";
import Svg, { Path, Circle, Rect } from "react-native-svg";
import {
  SafeAreaView,
  useSafeAreaInsets,
} from "react-native-safe-area-context";
import { useLocalSearchParams, useRouter } from "expo-router";
import { useLocales } from "expo-localization";
import { callAgent, closeAgent } from "../native/agent";
import { languageFromLocales, type Language } from "../i18n";
import { accountTextFor, type AccountText } from "../i18n/accounts";
import { permissionTextFor } from "../i18n/permissions";
import { proactiveTextFor } from "../i18n/proactive";
import {
  systemAiTextFor,
  type SystemAiScene,
  type SystemAiText,
} from "../i18n/systemAi";
import {
  hasAnyGrant,
  rootExposure,
  type AppPermissionsSnapshot,
} from "../model/appPermissions";
import { createNativeAppPermissionsRepository } from "../model/appPermissionsRepository";
import { activeSources } from "../model/proactiveEvents";
import { createEventsRepository } from "../native/proactive";
import { AgyGeminiAccount } from "../settings/AccountSettings";
import { AudioSettingsSection } from "../settings/AudioSettingsSection";
import { GitHubPollerSettings, githubEntrySummary, useGithubStatus } from "../settings/GitHubSettings";
import { githubTextFor } from "../i18n/github";
import { connectTextFor } from "../i18n/connect";
import { connectEntrySummary, mergeConnectNodes, parseRemoteNodes, type HaiproNode } from "../model/connect";
import { parseScreenList } from "../model/screens";
import { useChatAppearance } from "../chat/chatTheme";
import { engineLabel, LIVE_PROVIDERS, useLiveProvider } from "../chat/useLiveTalk";
import { saveChatAppearance } from "../native/chatAppearance";
import { useTakuFonts } from "../theme/useTakuFonts";
import { AGY_MODE, accountsSummary, connectionChoices, connectionSummary, connectionWarnings, type AssistantConnection } from "../model/assistantConnection";
import { modelLabel, sceneModels, sceneView, type SceneModel } from "../model/systemAiScenes";
import { colors } from "../theme";

type State = {
  enabled: boolean;
  assistScreenshotsEnabled: boolean;
  /** The Gemini catalog from agy. */
  models: SceneModel[];
  /** Scene id to its Gemini model; "" or absent follows [defaultModel]. */
  scenes: Record<string, string>;
  /** The main assistant's Gemini model. */
  defaultModel: string;
  /** agy is signed in and ready. */
  connected: boolean;
  apps: { id: string; name: string; enabled: boolean }[];
  usage: UsageRecord[];
  audioAvailable: boolean;
};
type UsageRecord = {
  consumer: string;
  model: string;
  at: number;
  elapsedMs: number;
  status: string;
  code?: string;
};
type Section = "connection" | "account" | "audio" | "github";
const SECTION_KEYS: readonly Section[] = ["connection", "account", "audio", "github"];
function sectionTitle(section: Section, t: SystemAiText, language: Language): string {
  if (section === "connection") return t("mainAssistantConnection");
  if (section === "audio") return t("audioSectionTitle");
  if (section === "github") return githubTextFor(language)("title");
  return t("accounts");
}
/** Tolerates fields an older or partial read leaves out. */
function normalize(raw: Partial<State>): State {
  return {
    enabled: !!raw.enabled,
    assistScreenshotsEnabled: raw.assistScreenshotsEnabled !== false,
    models: Array.isArray(raw.models) ? raw.models : [],
    scenes: raw.scenes && typeof raw.scenes === "object" ? raw.scenes : {},
    defaultModel: typeof raw.defaultModel === "string" ? raw.defaultModel : "",
    connected: !!raw.connected,
    apps: Array.isArray(raw.apps) ? raw.apps : [],
    usage: Array.isArray(raw.usage) ? raw.usage : [],
    audioAvailable: !!raw.audioAvailable,
  };
}
function failure(error: unknown, t: SystemAiText): string {
  const message = error instanceof Error ? error.message : String(error);
  const known: Record<string, string> = {
    INVALID_ARGUMENT: t("errInvalidArgument"),
    INVALID_CONNECTION: t("errInvalidConnection"),
    APP_NOT_FOUND: t("errAppNotFound"),
    FEATURE_UNAVAILABLE: t("errFeatureUnavailable"),
    SETTINGS_CHANGED: t("errSettingsChanged"),
    AGY_NOT_INSTALLED: t("errAgyNotInstalled"),
    AGY_SIGN_IN_REQUIRED: t("errAgySignInRequired"),
    MODEL_UNAVAILABLE: t("errModelUnavailable"),
    TASKS_RUNNING: t("errTasksRunning"),
  };
  return known[message] ?? message;
}
function consumerName(consumer: string, t: SystemAiText): string {
  return ({ memory: t("consumerMemory"), "agent-ui": t("consumerAgentUi"), "org.agentos.audio": t("consumerAudio") } as Record<string, string>)[consumer] ?? consumer;
}
function usageStatusLabel(status: string, t: SystemAiText): string {
  return status === "completed" ? t("callStatusCompleted") : status === "canceled" ? t("callStatusCanceled") : t("callStatusIncomplete");
}
function usageReason(record: UsageRecord, t: SystemAiText): string {
  const reasons: Record<string, string> = {
    auth_required: t("usageAuthRequired"),
    quota: t("usageQuota"),
    timeout: t("usageTimeout"),
    rate_limited: t("usageRateLimited"),
    disabled: t("usageDisabled"),
    invalid_request: t("usageInvalidRequest"),
  };
  return reasons[record.code ?? ""] ?? (record.status === "completed" ? t("callStatusCompleted") : record.status === "canceled" ? t("callStatusCanceled") : t("usageConnectionUnavailable"));
}
const featureScenes: { scene: SystemAiScene; icon: string }[] = [
  { scene: "assistant", icon: "assistant" },
  { scene: "screen", icon: "screen" },
  { scene: "memory.text", icon: "memory" },
  { scene: "org.agentos.assistant.text", icon: "text" },
];
function modelName(id: string, models: SceneModel[], t: SystemAiText): string {
  return id ? modelLabel(id, models) : t("unnamedModel");
}
const light = {
  bg: "#F1F1F3",
  card: "#FFFFFF",
  ink: "#1B1B1B",
  sub: "#77777D",
  line: "#E9E9EC",
  soft: "#F3F3F5",
  overlay: "rgba(0,0,0,.35)",
};
const dark = {
  bg: "#141416",
  card: "#242427",
  ink: "#F5F5F5",
  sub: "#A8A8AE",
  line: "#38383D",
  soft: "#343438",
  overlay: "rgba(0,0,0,.65)",
};
type Palette = typeof light;
function Label({
  children,
  style,
  color,
  size = 16,
  medium = false,
}: {
  children: React.ReactNode;
  style?: object;
  color: string;
  size?: number;
  medium?: boolean;
}) {
  return (
    <Text
      style={[
        {
          fontFamily: medium ? "TakuChineseMedium" : "TakuChinese",
          color,
          fontSize: size,
          includeFontPadding: false,
        },
        style,
      ]}
    >
      {children}
    </Text>
  );
}
function Row({
  title,
  sub,
  onPress,
  palette,
  trailing = "›",
  icon,
  pausedLabel,
  issue,
}: {
  title: string;
  sub?: string;
  onPress: () => void;
  palette: Palette;
  trailing?: string;
  icon?: string;
  pausedLabel?: string;
  issue?: string;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      onPress={onPress}
      style={({ pressed }) => [
        styles.row,
        { borderBottomColor: palette.line, opacity: pressed ? 0.65 : 1 },
      ]}
    >
      {icon ? (
        <View style={[styles.icon, { backgroundColor: palette.soft }]}>
          <FeatureIcon name={icon} color={palette.ink} />
        </View>
      ) : null}
      <View style={{ flex: 1, gap: 4 }}>
        <Label color={palette.ink} medium>
          {title}
        </Label>
        {sub ? (
          <View style={{ flexDirection: "row", alignItems: "center", gap: 5 }}>
            {issue ? <View style={[styles.dot, { backgroundColor: "#CC2A4A" }]} /> : null}
            <Label color={issue ? "#CC2A4A" : palette.sub} size={13}>{issue || sub}</Label>
          </View>
        ) : null}
      </View>
      {pausedLabel ? <View style={[styles.badge, { backgroundColor: palette.soft }]}><Label color={palette.sub} size={12}>{pausedLabel}</Label></View> : null}
      {trailing ? <Label color={trailing === "✓" ? colors.brand : palette.sub} size={23}>{trailing}</Label> : null}
    </Pressable>
  );
}
function FeatureIcon({ name, color }: { name: string; color: string }) {
  const common = { stroke: color, strokeWidth: 1.7, strokeLinecap: "round" as const, strokeLinejoin: "round" as const, fill: "none" };
  const paths: Record<string, React.ReactNode> = {
    assistant: <Path d="M4 5h16v11H9l-5 4V5Z" />,
    vision: <><Rect x="3" y="4" width="18" height="16" rx="2" /><Circle cx="9" cy="9" r="1.5" /><Path d="m4 18 5-5 3 3 3-4 5 6" /></>,
    screen: <><Rect x="3" y="4" width="18" height="14" rx="2" /><Path d="M8 21h8M12 18v3M7 9h10M7 13h7" /></>,
    memory: <><Path d="M7 4h10a2 2 0 0 1 2 2v14l-7-3-7 3V6a2 2 0 0 1 2-2Z" /><Path d="M8 9h8M8 12h6" /></>,
    text: <Path d="M4 5h16M12 5v14M8 19h8M5 9v-4M19 9v-4" />,
    shield: <><Path d="M12 3 5 6v5c0 4.5 3 8.3 7 10 4-1.7 7-5.5 7-10V6l-7-3Z" /><Path d="m9 12 2 2 4-4" /></>,
    proactive: <Path d="M13 3 5 13.5h6L10 21l8-10.5h-6L13 3Z" />,
    connect: <><Rect x="4" y="5" width="16" height="10" rx="2" /><Path d="M2.5 18.5h19l-1.5-3.5H4z" /></>,
    account: <><Circle cx="12" cy="8.5" r="3.5" /><Path d="M5 20a7 7 0 0 1 14 0" /></>,
  };
  return <Svg width={24} height={24} viewBox="0 0 24 24" {...common}>{paths[name]}</Svg>;
}
function ManagementDetails({ section, palette, language, t, accountText, onUpdated, onOpenAccounts }: {
  section: Section;
  onOpenAccounts?: () => void;
  palette: Palette;
  language: Language;
  t: SystemAiText;
  accountText: AccountText;
  onUpdated: () => void;
}) {
  const [connection, setConnection] = useState<AssistantConnection | null>(null);
  const [error, setError] = useState("");
  const [operationError, setOperationError] = useState("");
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const active = useRef(true);
  const loading = useRef(false);
  const changing = useRef(false);
  const refresh = useCallback(async () => {
    // The account page reads its own state (AgyGeminiAccount).
    if (section !== "connection" || loading.current || changing.current) return;
    loading.current = true;
    setBusy(true);
    try {
      const value = await callAgent<AssistantConnection>("manageSystemAi", { operation: "readConnection" });
      if (active.current) { setConnection(value); setError(""); }
    } catch (problem) {
      if (active.current) setError(failure(problem, t));
    } finally {
      loading.current = false;
      if (active.current) setBusy(false);
    }
  }, [section, t]);
  useEffect(() => {
    active.current = true;
    // Read the owning service when this sheet opens or its native flow returns.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void refresh();
    const subscription = AppState.addEventListener("change", (state) => { if (state === "active") void refresh(); });
    return () => { active.current = false; subscription.remove(); };
  }, [refresh]);
  const select = async (model: string) => {
    if (changing.current || loading.current) return;
    changing.current = true;
    setBusy(true);
    setNotice("");
    setOperationError("");
    try {
      await callAgent("manageSystemAi", { operation: "selectConnection", mode: AGY_MODE, model });
      if (active.current) setNotice(t("updated"));
      onUpdated();
    } catch (problem) {
      if (active.current) setOperationError(failure(problem, t));
    } finally {
      changing.current = false;
      if (active.current) { setBusy(false); void refresh(); }
    }
  };
  if (section === "account") return <View style={{ gap: 12 }}>
    <AgyGeminiAccount palette={palette} t={accountText} onChanged={onUpdated} />
  </View>;
  return <View style={{ gap: 12 }}>
    {error ? <Label color="#CC2A4A" size={14}>{error}</Label> : null}
    {operationError ? <Label color="#CC2A4A" size={14}>{operationError}</Label> : null}
    {notice ? <Label color={palette.ink} size={14}>{notice}</Label> : null}
    {!connection && !error ? <ActivityIndicator color={colors.brand} /> : null}
    {connection ? <>
      <Label color={palette.sub} size={14}>{connectionSummary(connection.model)} · {t("runsAgyOnPhone")}</Label>
      {connectionChoices(connection, language).map((choice) => <Row key={choice.key} palette={palette} title={choice.title} sub={choice.sub}
        trailing={choice.selected ? "✓" : choice.model ? "" : "›"}
        onPress={() => {
          if (busy) return;
          if (choice.model) { if (!choice.selected) void select(choice.model); }
          else onOpenAccounts?.();
        }} />)}
      {connectionWarnings(connection, language).map((warning) => <Label key={warning} color="#CC2A4A" size={14}>{warning}</Label>)}
      <Label color={palette.sub} size={13}>{t("modelAppliesNextTurn")}</Label>
    </> : null}
    {busy ? <ActivityIndicator color={colors.brand} /> : null}
    <Pressable accessibilityRole="button" disabled={busy} style={styles.managementLink} onPress={() => void refresh()}>
      <Label color={palette.ink} medium>{t("refresh")}</Label>
    </Pressable>
  </View>;
}
export default function SystemAiScreen() {
  const router = useRouter();
  const params = useLocalSearchParams<{ section?: string }>();
  const section = typeof params.section === "string" && (SECTION_KEYS as readonly string[]).includes(params.section) ? params.section as Section : null;
  const setSection = useCallback((next: Section | null) => router.setParams({ section: next ?? "" }), [router]);
  const [fonts, fontError] = useTakuFonts();
  const insets = useSafeAreaInsets();
  const palette = useColorScheme() === "dark" ? dark : light;
  const language = languageFromLocales(useLocales());
  const t = systemAiTextFor(language);
  // The chat's background (Settings.Secure taku_chat_appearance); Dark is the default.
  const chatAppearance = useChatAppearance();
  const liveEngine = useLiveProvider();
  const permissionText = permissionTextFor(language);
  const proactiveText = proactiveTextFor(language);
  const accountText = accountTextFor(language);
  // Sign-in and key entry are a page of this screen, not a sheet: a sheet is a separate window,
  // which the screenshot protection for one-time codes and key fields would not cover.
  const accountPage = section === "account";
  const audioPage = section === "audio";
  // The GitHub token field is a credential too: its own page, for the same reason.
  const githubPage = section === "github";
  const subPage = accountPage || audioPage || githubPage;
  const sheetSection = subPage ? null : section;
  const githubText = githubTextFor(language);
  const connectText = connectTextFor(language);
  const [connectNodes, setConnectNodes] = useState<HaiproNode[]>([]);
  const githubStatus = useGithubStatus(!subPage);
  const [permissions, setPermissions] = useState<AppPermissionsSnapshot | null>(null);
  const [permissionRepository] = useState(() =>
    createNativeAppPermissionsRepository((action, params) => callAgent(action, params)),
  );
  const [proactivity, setProactivity] = useState<{ sources: number; waiting: number } | null>(null);
  const [eventsRepository] = useState(createEventsRepository);
  const [data, setData] = useState<State | null>(null),
    [error, setError] = useState(false),
    [scene, setScene] = useState<SystemAiScene | null>(null),
    [busy, setBusy] = useState(false),
    [undo, setUndo] = useState<Record<string, unknown> | null>(null);
  const mounted = useRef(true),
    inFlight = useRef(false),
    updating = useRef(false),
    foreground = useRef(
      AppState.currentState !== "background" &&
        AppState.currentState !== "inactive",
    );
  const refresh = useCallback(async () => {
    if (!foreground.current || inFlight.current || updating.current) return;
    inFlight.current = true;
    try {
      const next = normalize(await callAgent<Partial<State>>("readSystemAi"));
      if (mounted.current) {
        setData(next);
        setError(false);
      }
    } catch {
      if (mounted.current) setError(true);
    } finally {
      inFlight.current = false;
    }
  }, []);
  useEffect(() => {
    if (!undo) return;
    const timer = setTimeout(() => setUndo(null), 6000);
    return () => clearTimeout(timer);
  }, [undo]);
  useEffect(() => {
    mounted.current = true;
    // Polls the native system AI state (external system); state is set only after the async read resolves.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    void refresh();
    const timer = setInterval(() => void refresh(), 2500);
    const sub = AppState.addEventListener("change", (s) => {
      foreground.current = s === "active";
      if (foreground.current) void refresh();
    });
    return () => {
      mounted.current = false;
      clearInterval(timer);
      sub.remove();
    };
  }, [refresh]);
  useEffect(() => {
    let active = true;
    // Summary for the Proactivity entry: how many sources are on and how many proposals wait.
    // Without an answer (older system, gateway offline) the entry keeps its static subtitle.
    const readProactivity = () => {
      void (async () => {
        const bindings = await eventsRepository.bindings();
        if (!bindings.ok) return;
        const proposals = await eventsRepository.proposals();
        if (active) setProactivity({ sources: activeSources(bindings.value), waiting: proposals.ok ? proposals.value.length : 0 });
      })();
    };
    readProactivity();
    const sub = AppState.addEventListener("change", (s) => {
      if (s === "active") readProactivity();
    });
    return () => {
      active = false;
      sub.remove();
    };
  }, [eventsRepository]);
  useEffect(() => {
    let active = true;
    // Summary for the App permissions entry. Without a snapshot (older system, gateway offline)
    // the entry falls back to its static subtitle; the permissions screen explains the failure.
    const readPermissions = () => {
      void permissionRepository.read().then((result) => {
        if (active && result.ok) setPermissions(result.value);
      });
    };
    readPermissions();
    const sub = AppState.addEventListener("change", (s) => {
      if (s === "active") readPermissions();
    });
    return () => {
      active = false;
      sub.remove();
    };
  }, [permissionRepository]);
  useEffect(() => {
    if (params.section === "connect") router.replace("/connect");
  }, [router, params.section]);
  useEffect(() => {
    let active = true;
    const readConnect = () => {
      void Promise.allSettled([
        callAgent<Record<string, unknown>>("remote/nodes", {}),
        callAgent<Record<string, unknown>>("screens", { operation: "list", args: {} }),
      ]).then(([remoteRes, screensRes]) => {
        if (!active) return;
        const remoteNodes = remoteRes.status === "fulfilled" ? parseRemoteNodes(remoteRes.value).nodes : [];
        const screens = screensRes.status === "fulfilled" ? parseScreenList(screensRes.value) : [];
        setConnectNodes(mergeConnectNodes({ remoteNodes, screens }));
      });
    };
    readConnect();
    const sub = AppState.addEventListener("change", (s) => {
      if (s === "active") readConnect();
    });
    return () => {
      active = false;
      sub.remove();
    };
  }, []);
  const permissionSummary = permissions
    ? [
        permissionText.mode(permissions.mode),
        permissions.apps.some((app) => hasAnyGrant(app.effectiveScopes))
          ? permissionText("entryAllowed", {
              n: permissions.apps.filter((app) => hasAnyGrant(app.effectiveScopes)).length,
            })
          : null,
      ]
        .filter(Boolean)
        .join(" · ")
    : permissionText("entrySubtitle");
  const proactivitySummary = proactivity
    ? [
        proactivity.sources
          ? proactiveText.plural("entrySourceOne", "entrySources", proactivity.sources)
          : proactiveText("entryOff"),
        proactivity.waiting
          ? proactiveText.plural("entryWaitingOne", "entryWaiting", proactivity.waiting)
          : null,
      ]
        .filter(Boolean)
        .join(" · ")
    : proactiveText("entrySubtitle");
  const permissionIssue =
    permissions && rootExposure(permissions) === "all"
      ? `${permissionText.mode(permissions.mode)} · ${permissionText("entryRootForAll")}`
      : undefined;
  const mutate = async (
    action: Parameters<typeof callAgent>[0],
    params: Record<string, unknown>,
  ) => {
    if (updating.current) return false;
    updating.current = true;
    setBusy(true);
    setUndo(null);
    try {
      const result = await callAgent<{ undo?: Record<string, unknown> }>(
        action,
        params,
      );
      if (result.undo) setUndo(result.undo);
      else
        ToastAndroid.show(
          action === "restoreSystemAi" ? t("undone") : t("updated"),
          ToastAndroid.SHORT,
        );
      return true;
    } catch {
      ToastAndroid.show(t("updateFailed"), ToastAndroid.LONG);
      return false;
    } finally {
      updating.current = false;
      setBusy(false);
      void refresh();
    }
  };
  const back = useCallback(() => {
    if (router.canGoBack()) {
      router.back();
      return;
    }
    router.replace("/");
    void closeAgent();
  }, [router]);
  const openFeature = async (feature: "ime" | "memory") => {
    try { await callAgent("manageSystemAi", { operation: "openFeature", feature }); }
    catch (problem) { ToastAndroid.show(failure(problem, t), ToastAndroid.LONG); }
  };
  useEffect(() => {
    const sub = BackHandler.addEventListener("hardwareBackPress", () => {
      if (scene) {
        setScene(null);
        return true;
      }
      if (section) {
        setSection(null);
        return true;
      }
      back();
      return true;
    });
    return () => sub.remove();
  }, [back, scene, section, setSection]);
  if ((!fonts && !fontError) || (!data && !error))
    return (
      <SafeAreaView style={[styles.center, { backgroundColor: palette.bg }]}>
        <ActivityIndicator color={colors.brand} />
        <Label color={palette.sub} style={{ marginTop: 12 }}>
          {t("readingSettings")}
        </Label>
      </SafeAreaView>
    );
  if (!data)
    return (
      <SafeAreaView style={[styles.center, { backgroundColor: palette.bg }]}>
        <Label color={palette.ink} medium>
          {t("unavailableTitle")}
        </Label>
        <Label color={palette.sub} size={14} style={{ marginTop: 8 }}>
          {t("unavailableBody")}
        </Label>
        <Pressable onPress={() => void refresh()} style={styles.retry}>
          <Label color={palette.ink}>{t("retry")}</Label>
        </Pressable>
      </SafeAreaView>
    );
  const featureSub = (scene: SystemAiScene): string => {
    if (scene === "assistant") return connectionSummary(data.defaultModel);
    const view = sceneView(scene, data.scenes, data.defaultModel, data.models);
    if (view.kind === "chosen") return modelName(view.model, data.models, t);
    return view.model ? t("followsDefault", { model: modelName(view.model, data.models, t) }) : t("followsDefaultPlain");
  };
  const featureIssue = (scene: SystemAiScene): string | undefined => {
    if (!data.connected) return t("notSignedIn");
    if (scene === "assistant") return undefined;
    const view = sceneView(scene, data.scenes, data.defaultModel, data.models);
    return view.kind === "chosen" && !view.available ? t("modelUnavailable") : undefined;
  };
  const sceneChoices = scene ? sceneModels(scene, data.models) : [];
  const sceneChosen = scene ? data.scenes[scene] ?? "" : "";
  const bindScene = (model: string) => {
    const target = scene;
    setScene(null);
    if (target && model !== (data.scenes[target] ?? "")) void mutate("bindSystemAiModel", { scene: target, model });
  };
  return (
    <SafeAreaView
      style={{ flex: 1, backgroundColor: palette.bg }}
      edges={["top", "bottom"]}
    >
      <StatusBar
        barStyle={palette === dark ? "light-content" : "dark-content"}
      />
      <View style={styles.header}>
        <Pressable
          onPress={subPage ? () => setSection(null) : back}
          accessibilityRole="button"
          accessibilityLabel={t("back")}
          style={styles.back}
        >
          <Text style={{ fontSize: 28, color: palette.ink }}>‹</Text>
        </Pressable>
        <Label color={palette.ink} size={22} medium style={{ flex: 1 }}>
          {subPage && section ? sectionTitle(section, t, language) : t("title")}
        </Label>
      </View>
      {githubPage ? (
        <KeyboardAvoidingView behavior="padding" style={{ flex: 1 }}>
          <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">
            <View style={[styles.card, styles.page, { backgroundColor: palette.card }]}>
              <GitHubPollerSettings palette={palette} language={language} />
            </View>
          </ScrollView>
        </KeyboardAvoidingView>
      ) : accountPage ? (
        <KeyboardAvoidingView behavior="padding" style={{ flex: 1 }}>
          <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">
            <View style={[styles.card, styles.page, { backgroundColor: palette.card }]}>
              <ManagementDetails key="account" section="account" palette={palette} language={language} t={t} accountText={accountText}
                onUpdated={() => void refresh()} />
            </View>
          </ScrollView>
        </KeyboardAvoidingView>
      ) : audioPage ? (
        <KeyboardAvoidingView behavior="padding" style={{ flex: 1 }}>
          <ScrollView contentContainerStyle={styles.content} keyboardShouldPersistTaps="handled">
            <AudioSettingsSection palette={palette} t={t} onChanged={() => void refresh()} />
          </ScrollView>
        </KeyboardAvoidingView>
      ) : (
      <ScrollView contentContainerStyle={styles.content}>
        {error && (
          <Pressable
            onPress={() => void refresh()}
            style={{ marginBottom: 16 }}
          >
            <Label color="#CC2A4A" size={13}>
              {t("refreshFailed")}
            </Label>
          </Pressable>
        )}
            <View style={[styles.card, { backgroundColor: palette.card }]}>
              <View style={styles.switchRow}>
                <View style={{ flex: 1, gap: 4 }}>
                  <Label color={palette.ink} medium>
                    {t("enableTitle")}
                  </Label>
                  <Label color={palette.sub} size={13}>
                    {t("enableSubtitle")}
                  </Label>
                </View>
                <Switch
                  disabled={busy}
                  value={data.enabled}
                  onValueChange={(enabled) =>
                    void mutate("setSystemAi", { enabled })
                  }
                  trackColor={{ true: colors.brand, false: palette.line }}
                  thumbColor="#fff"
                />
              </View>
            </View>
            <View style={[styles.card, styles.manage, { backgroundColor: palette.card }]}>
              <Row
                palette={palette}
                title={permissionText("title")}
                sub={permissionSummary}
                issue={permissionIssue}
                icon="shield"
                onPress={() => router.push("/app-permissions")}
              />
              <Row
                palette={palette}
                title={proactiveText("title")}
                sub={proactivitySummary}
                icon="proactive"
                onPress={() => router.push("/proactive-events")}
              />
              <Row
                palette={palette}
                title={connectText("entryTitle")}
                sub={connectEntrySummary(connectNodes, language)}
                icon="connect"
                onPress={() => router.push("/connect")}
              />
            </View>
            <View style={styles.section}>
              <Label color={palette.ink} size={18} medium>
                {t("featuresTitle")}
              </Label>
              <Label color={palette.sub} size={13} style={{ marginTop: 4 }}>
                {t("featuresSubtitle")}
              </Label>
            </View>
            <View style={[styles.card, { backgroundColor: palette.card }]}>
              {featureScenes.map((f) => (
                <Row
                  key={f.scene}
                  palette={palette}
                  title={t.scene(f.scene)}
                  sub={featureSub(f.scene)}
                  icon={f.icon}
                  issue={featureIssue(f.scene)}
                  onPress={() => {
                    if (f.scene === "assistant") setSection("connection");
                    else setScene(f.scene);
                  }}
                />
              ))}
            </View>
            <View style={styles.section}>
              <Label color={palette.ink} size={18} medium>{t("appearanceTitle")}</Label>
            </View>
            <View style={[styles.card, { backgroundColor: palette.card }]}>
              {(["dark", "light"] as const).map((option) => <Row key={option} palette={palette}
                title={t(option === "dark" ? "appearanceDark" : "appearanceLight")}
                sub={t(option === "dark" ? "appearanceDarkSubtitle" : "appearanceLightSubtitle")}
                trailing={chatAppearance === option ? "✓" : ""}
                onPress={() => {
                  if (option !== chatAppearance && !saveChatAppearance(option)) ToastAndroid.show(t("appearanceFailed"), ToastAndroid.SHORT);
                }} />)}
            </View>
            <View style={styles.section}>
              <Label color={palette.ink} size={18} medium>{t("liveEngineTitle")}</Label>
              <Label color={palette.sub} size={13} style={{ marginTop: 4 }}>
                {t("liveEngineSubtitle")}
              </Label>
            </View>
            <View testID="live-provider-settings" style={[styles.card, { backgroundColor: palette.card }]}>
              {LIVE_PROVIDERS.map((option) => <Row key={option} palette={palette}
                title={`${engineLabel(option)}${option === "gemini-live" ? t("liveEngineDefault") : t("liveEngineFallback")}`}
                sub={option === "gemini-live" ? t("liveEngineGeminiSub") : t("liveEngineFalSub")}
                issue={liveEngine.error && liveEngine.provider === option ? t("liveEngineSwitchFailed") : undefined}
                trailing={liveEngine.provider === option ? "✓" : ""}
                onPress={() => {
                  if (!liveEngine.busy && option !== liveEngine.provider) void liveEngine.choose(option);
                }} />)}
            </View>
            <View style={styles.section}>
              <Label color={palette.ink} size={18} medium>{t("accountAndConnection")}</Label>
            </View>
            <View style={[styles.card, { backgroundColor: palette.card }]}>
              <Row palette={palette} title={t("mainAssistantConnection")}
                sub={connectionSummary(data.defaultModel)}
                onPress={() => setSection("connection")} />
              <Row palette={palette} title={t("accounts")}
                sub={accountsSummary(data.connected, language)}
                issue={data.connected ? undefined : t("notSignedIn")}
                onPress={() => setSection("account")} />
              <Row palette={palette} title={githubText("title")}
                sub={githubEntrySummary(githubStatus, githubText)}
                issue={githubStatus && githubStatus.status.tokenConfigured && githubStatus.status.pauseReason === "unauthorized" ? githubText("summaryUnauthorized") : undefined}
                onPress={() => setSection("github")} />
            </View>
            <View style={styles.section}>
              <Label color={palette.ink} size={18} medium>{t("appsAndFeatures")}</Label>
            </View>
            <View style={[styles.card, { backgroundColor: palette.card }]}>
              {data.apps.map((app) => <View key={app.id} style={styles.switchRow}>
                <View style={{ flex: 1, gap: 4 }}>
                  <Label color={palette.ink} medium>{t("allowAppAi", { app: app.name })}</Label>
                  <Label color={palette.sub} size={13}>{app.id === "memory" ? t("allowAppMemorySub")
                    : app.id === "agent-ui" ? t("allowAppAgentUiSub")
                    : t("allowAppDefaultSub")}</Label>
                </View>
                <Switch accessibilityLabel={t("allowAppAi", { app: app.name })} disabled={busy} value={app.enabled}
                  onValueChange={(enabled) => void mutate("manageSystemAi", { operation: "setApp", app: app.id, enabled })}
                  trackColor={{ true: colors.brand, false: palette.line }} thumbColor="#fff" />
              </View>)}
              <Row palette={palette} title={t("inputMethodSettings")} sub={t("inputMethodSettingsSub")} onPress={() => void openFeature("ime")} />
              <Row palette={palette} title={t("memorySettings")} sub={t("memorySettingsSub")} onPress={() => void openFeature("memory")} />
              <Row palette={palette} title={t("takuAudio")} sub={data.audioAvailable ? t("takuAudioSub") : t("takuAudioUnavailableSub")} onPress={() => setSection("audio")} />
              <Row palette={palette} title={t("backgroundWorkspaces")} sub={t("backgroundWorkspacesSub")} onPress={() => router.push("/workspaces")} />
              <View style={styles.switchRow}>
                <View style={{ flex: 1, gap: 4 }}>
                  <Label color={palette.ink} medium>{t("allowAssistScreenshots")}</Label>
                  <Label color={palette.sub} size={13}>{t("allowAssistScreenshotsSub")}</Label>
                </View>
                <Switch accessibilityLabel={t("allowAssistScreenshots")} disabled={busy} value={data.assistScreenshotsEnabled}
                  onValueChange={(enabled) => void mutate("manageSystemAi", { operation: "setAssistScreenshots", enabled })}
                  trackColor={{ true: colors.brand, false: palette.line }} thumbColor="#fff" />
              </View>
            </View>
            <View style={styles.section}>
              <Label color={palette.ink} size={18} medium>{t("recentCalls")}</Label>
              <Label color={palette.sub} size={13} style={{ marginTop: 4 }}>{t("recentCallsSub")}</Label>
            </View>
            <View style={[styles.card, { backgroundColor: palette.card }]}>
              {data.usage.length ? data.usage.slice().reverse().map((record, index) => <Row key={`${record.at}-${index}`} palette={palette}
                title={`${consumerName(record.consumer, t)} · ${usageStatusLabel(record.status, t)}`}
                sub={`${modelName(record.model, data.models, t)} · ${t("callDurationSeconds", { seconds: (record.elapsedMs / 1000).toFixed(1) })}`}
                onPress={() => Alert.alert(t("callDetailsTitle"), `${consumerName(record.consumer, t)}\n${modelName(record.model, data.models, t)}\n${new Date(record.at).toLocaleString()}\n${usageReason(record, t)}`)} />)
                : <View style={styles.empty}><Label color={palette.sub} size={14}>{t("noRecentCalls")}</Label></View>}
            </View>
            <Pressable accessibilityRole="button" style={styles.managementLink} onPress={() => void refresh()}>
              <Label color={palette.ink} medium>{t("refreshConnectionAndCalls")}</Label>
            </Pressable>
      </ScrollView>
      )}
      {undo && (
        <View
          style={[
            styles.undo,
            { backgroundColor: palette.ink, bottom: insets.bottom + 24 },
          ]}
        >
          <Label color={palette.bg} size={14} style={{ flex: 1 }}>
            {t("updated")}
          </Label>
          <Pressable
            accessibilityRole="button"
            onPress={() => {
              const receipt = undo;
              setUndo(null);
              void mutate("restoreSystemAi", { undo: receipt });
            }}
          >
            <Label color={palette.bg} medium>
              {t("undo")}
            </Label>
          </Pressable>
        </View>
      )}
      <Modal
        visible={scene !== null}
        transparent
        animationType="slide"
        onRequestClose={() => setScene(null)}
      >
        <View style={[styles.modal, { backgroundColor: palette.overlay }]}>
          <Pressable style={{ flex: 1 }} onPress={() => setScene(null)} />
          <View
            style={[
              styles.sheet,
              {
                backgroundColor: palette.card,
                paddingBottom: Math.max(insets.bottom, 16) + 20,
              },
            ]}
          >
            <View style={[styles.grabber, { backgroundColor: palette.line }]} />
            <Label color={palette.ink} size={20} medium>
              {t("selectModel")}
            </Label>
            <Label
              color={palette.sub}
              size={14}
              style={{ marginTop: 5, marginBottom: 16 }}
            >
              {scene ? t.scene(scene) : ""} · {t("appliesImmediately")}
            </Label>
            <ScrollView style={{ maxHeight: 420 }}>
              {sceneChoices.length ? <>
                <Row palette={palette} title={t("useDefault")}
                  sub={data.defaultModel ? modelName(data.defaultModel, data.models, t) : t("followsDefaultPlain")}
                  trailing={sceneChosen === "" ? "✓" : ""} onPress={() => bindScene("")} />
                {sceneChoices.map((model) => <Row key={model.id} palette={palette} title={modelName(model.id, data.models, t)}
                  sub={model.id} trailing={sceneChosen === model.id ? "✓" : ""} onPress={() => bindScene(model.id)} />)}
              </> : (
                <View style={styles.empty}>
                  <Label color={palette.ink} medium>{t("noModelsTitle")}</Label>
                  <Label color={palette.sub} size={13}>{t("noModelsBody")}</Label>
                </View>
              )}
            </ScrollView>
            {!data.connected ? <Pressable accessibilityRole="button" style={styles.managementLink} onPress={() => { setScene(null); setSection("account"); }}>
              <Label color={palette.ink} medium>{sectionTitle("account", t, language)}  ›</Label>
            </Pressable> : null}
          </View>
        </View>
      </Modal>
      <Modal visible={sheetSection !== null} transparent animationType="slide" onRequestClose={() => setSection(null)}>
        <View style={[styles.modal, { backgroundColor: palette.overlay }]}>
          <Pressable accessibilityLabel={t("closeSettingsDetails")} style={{ flex: 1 }} onPress={() => setSection(null)} />
          <View style={[styles.sheet, { backgroundColor: palette.card, maxHeight: "85%", paddingBottom: Math.max(insets.bottom, 16) + 20 }]}>
            <View style={[styles.grabber, { backgroundColor: palette.line }]} />
            <View style={{ flexDirection: "row", alignItems: "center", marginBottom: 16 }}>
              <Label color={palette.ink} size={20} medium style={{ flex: 1 }}>{sheetSection ? sectionTitle(sheetSection, t, language) : ""}</Label>
              <Pressable accessibilityRole="button" style={{ padding: 10 }} onPress={() => setSection(null)}><Label color={palette.ink} size={14}>{t("done")}</Label></Pressable>
            </View>
            <ScrollView>
              {sheetSection ? <ManagementDetails key={sheetSection} section={sheetSection} palette={palette} language={language} t={t} accountText={accountText} onUpdated={() => void refresh()}
                onOpenAccounts={() => setSection("account")} /> : null}
            </ScrollView>
          </View>
        </View>
      </Modal>
    </SafeAreaView>
  );
}
const styles = StyleSheet.create({
  center: { flex: 1, justifyContent: "center", alignItems: "center" },
  header: {
    minHeight: 64,
    paddingVertical: 8,
    flexDirection: "row",
    alignItems: "center",
    paddingHorizontal: 16,
    gap: 8,
  },
  back: {
    width: 40,
    height: 48,
    justifyContent: "center",
    alignItems: "center",
  },
  content: { paddingHorizontal: 20, paddingBottom: 36 },
  card: { borderRadius: 16, overflow: "hidden" },
  switchRow: {
    minHeight: 64,
    paddingHorizontal: 16,
    paddingVertical: 8,
    flexDirection: "row",
    alignItems: "center",
    gap: 12,
  },
  section: { marginTop: 24, marginBottom: 12 },
  row: {
    minHeight: 64,
    paddingHorizontal: 16,
    paddingVertical: 8,
    flexDirection: "row",
    alignItems: "center",
    gap: 12,
    borderBottomWidth: StyleSheet.hairlineWidth,
  },
  icon: {
    width: 40,
    height: 40,
    borderRadius: 12,
    alignItems: "center",
    justifyContent: "center",
  },
  badge: { borderRadius: 12, paddingHorizontal: 8, paddingVertical: 4 },
  managementLink: { paddingVertical: 16, alignItems: "center" },
  manage: { marginTop: 24 },
  dot: { width: 8, height: 8, borderRadius: 4 },
  page: { padding: 16 },
  empty: { padding: 24, gap: 8 },
  modal: { flex: 1, justifyContent: "flex-end" },
  sheet: {
    borderTopLeftRadius: 24,
    borderTopRightRadius: 24,
    padding: 20,
    paddingBottom: 36,
  },
  grabber: {
    width: 36,
    height: 4,
    borderRadius: 4,
    alignSelf: "center",
    marginBottom: 20,
  },
  retry: { padding: 18 },
  undo: {
    position: "absolute",
    left: 20,
    right: 20,
    bottom: 24,
    borderRadius: 12,
    paddingHorizontal: 16,
    paddingVertical: 14,
    flexDirection: "row",
    alignItems: "center",
  },
});
