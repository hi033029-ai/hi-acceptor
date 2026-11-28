import { useCallback, useEffect, useRef, useState } from "react";
import { AppState, Alert, BackHandler, Platform, Pressable, ScrollView, Text, TextInput, View } from "react-native";
import * as Location from "expo-location";
import { useRouter } from "expo-router";
import { ScreenContainer } from "@/components/screen-container";
import { AreaPicker } from "@/components/AreaPicker";
import { getNativeStatus, hasNativeAcceptor, isAccessibilityEnabled, launchDriverApp, openAccessibilitySettings, openAppSettings, saveNativeSettings, setOperationEnabled } from "@/lib/hi-acceptor-native";
import { DEFAULT_SETTINGS, DRIVER_APPS, MAX_EXCLUDED_AREAS, createArea, loadSettings, normalizeRuleNumber, saveOperationEnabled, saveSettings, type StoredSettings } from "@/lib/hi-acceptor-store";
import type { AreaCircle } from "@/lib/ride-rules";
import { languageNames, loadLanguage, saveLanguage, translations, type AppLanguage } from "@/lib/i18n";

const ink = "#142846";
const muted = "#526781";
const teal = "#1764D6";
const tealDark = "#1558B8";
const border = "#DBE5F1";
const red = "#B34842";

async function collectAreaNames(latitude: number, longitude: number, radiusMeters: number) {
  const offsets = [[0, 0], [0.45, 0], [-0.45, 0], [0, 0.45], [0, -0.45]];
  const results = await Promise.all(offsets.map(async ([north, east]) => {
    const lat = latitude + (radiusMeters * north) / 111_320;
    const lng = longitude + (radiusMeters * east) / (111_320 * Math.max(0.2, Math.cos(latitude * Math.PI / 180)));
    return Location.reverseGeocodeAsync({ latitude: lat, longitude: lng }).catch(() => []);
  }));
  const names = new Set<string>();
  for (const places of results) {
    for (const place of places) {
      for (const value of [place.name, place.street, place.district, place.subregion, place.city, place.region]) {
        if (value?.trim()) names.add(value.trim());
      }
    }
  }
  return [...names].slice(0, 40);
}

type EditingArea = { draft: Pick<AreaCircle, "latitude" | "longitude" | "radiusMeters">; label: string };

export default function HomeScreen() {
  const [settings, setSettings] = useState<StoredSettings>(DEFAULT_SETTINGS);
  const router = useRouter();
  const [accessibility, setAccessibility] = useState(false);
  const [enabled, setEnabled] = useState(false);
  const [connected, setConnected] = useState(false);
  const [driverStatus, setDriverStatus] = useState<string>();
  const [saved, setSaved] = useState(false);
  const [changingLanguage, setChangingLanguage] = useState(false);
  const [working, setWorking] = useState(false);
  const workingRef = useRef(false);
  const [editingArea, setEditingArea] = useState<EditingArea | null>(null);
  const [language, setLanguage] = useState<AppLanguage | null>(null);
  const [languageDraft, setLanguageDraft] = useState<AppLanguage>("en");
  const settingsRef = useRef<StoredSettings>(DEFAULT_SETTINGS);
  const settingsRevision = useRef(0);
  const savingAreaRef = useRef(false);
  const [savingArea, setSavingArea] = useState(false);
  const saveQueueRef = useRef<Promise<void>>(Promise.resolve());
  const text = translations[language ?? "en"];
  const queuePersist = (next: StoredSettings) => {
    const task = saveQueueRef.current.catch(() => undefined).then(async () => {
      await saveSettings(next);
      await saveNativeSettings({ ...next, targetPackage: DRIVER_APPS[next.targetApp].packageName });
    });
    saveQueueRef.current = task;
    return task;
  };

  const refresh = useCallback(async () => {
    const revision = settingsRevision.current;
    await saveQueueRef.current.catch(() => undefined);
    const [stored, allowed, nativeStatus] = await Promise.all([
      loadSettings(), isAccessibilityEnabled(), getNativeStatus(),
    ]);
    if (settingsRevision.current === revision) {
      settingsRef.current = stored;
      setSettings(stored);
      if (hasNativeAcceptor) {
        const sync = saveQueueRef.current.catch(() => undefined).then(async () => {
          if (settingsRevision.current === revision) {
            await saveNativeSettings({ ...stored, targetPackage: DRIVER_APPS[stored.targetApp].packageName });
          }
        });
        saveQueueRef.current = sync;
        void sync.catch(() => undefined);
      }
    }
    setAccessibility(allowed);
    setConnected(hasNativeAcceptor && nativeStatus.connected);
    setDriverStatus(nativeStatus.lastEvent);
    setEnabled(hasNativeAcceptor && nativeStatus.enabled);
  }, []);

  useEffect(() => {
    void loadLanguage().then((stored) => {
      if (stored) {
        setLanguage(stored);
        setLanguageDraft(stored);
      }
    });
    void refresh();
    const subscription = AppState.addEventListener("change", (state) => { if (state === "active") void refresh(); });
    return () => subscription.remove();
  }, [refresh]);

  useEffect(() => {
    if (!hasNativeAcceptor) return;
    const id = setInterval(async () => {
      const status = await getNativeStatus().catch(() => null);
      if (status) {
        setAccessibility(status.accessibilityEnabled);
        setConnected(status.connected);
        setDriverStatus(status.lastEvent);
        setEnabled(status.enabled);
      }
    }, 2000);
    return () => clearInterval(id);
  }, []);

  const continueWithLanguage = async () => {
    await saveLanguage(languageDraft);
    setLanguage(languageDraft);
    setChangingLanguage(false);
  };

  useEffect(() => {
    if (!editingArea || Platform.OS !== "android") return;
    const subscription = BackHandler.addEventListener("hardwareBackPress", () => {
      if (!savingAreaRef.current) setEditingArea(null);
      return true;
    });
    return () => subscription.remove();
  }, [editingArea]);

  const persistSettings = (next: StoredSettings) => {
    settingsRevision.current += 1;
    settingsRef.current = next;
    setSettings(next);
    return queuePersist(next);
  };

  const update = <K extends keyof StoredSettings>(key: K, value: StoredSettings[K]) => {
    void persistSettings({ ...settingsRef.current, [key]: value }).catch(() => undefined);
  };

  const openAccessibility = () => {
    Alert.alert(
      text.accessibility,
      text.accessDisclosure,
      [
        { text: text.cancel, style: "cancel" },
        { text: text.agree, onPress: () => void openAccessibilitySettings() },
      ],
    );
  };

  const save = async () => {
    if (!/^[A-Z]{3}$/.test(settingsRef.current.currency)) {
      Alert.alert(text.regionCurrency, text.currencyHelp);
      return false;
    }
    const { minFare, maxFare, maxPickupMinutes } = settingsRef.current;
    if (![minFare, maxFare, maxPickupMinutes].every(Number.isFinite) || minFare < 0 || maxFare <= minFare || maxPickupMinutes <= 0) {
      Alert.alert(text.rideCriteria, text.rulesHelp);
      return false;
    }
    try {
      await queuePersist(settingsRef.current);
      setSaved(true);
      setTimeout(() => setSaved(false), 1800);
      return true;
    } catch {
      Alert.alert(text.saveFailed);
      return false;
    }
  };

  const toggleAutomation = async () => {
    if (workingRef.current) return;
    if (!hasNativeAcceptor) {
      Alert.alert(text.androidRequired);
      return;
    }
    if (!enabled && (!accessibility || !connected)) {
      openAccessibility();
      return;
    }

    workingRef.current = true;
    setWorking(true);
    try {
      if (enabled) {
        await setOperationEnabled(false);
        await saveOperationEnabled(false);
        setEnabled(false);
        return;
      }
      if (!(await save())) return;
      await saveOperationEnabled(true);
      await setOperationEnabled(true);
      await launchDriverApp();
      setEnabled(true);
    } catch {
      await setOperationEnabled(false).catch(() => undefined);
      await saveOperationEnabled(false).catch(() => undefined);
      const status = await getNativeStatus().catch(() => null);
      setEnabled(status?.enabled ?? enabled);
      Alert.alert(text.actionFailed, enabled ? text.stopHelp : text.startHelp);
    } finally {
      workingRef.current = false;
      setWorking(false);
    }
  };

  const beginAddArea = () => {
    if (settingsRef.current.excludedAreas.length >= MAX_EXCLUDED_AREAS) {
      Alert.alert(text.areaLimit);
      return;
    }
    const center = settings.region === "SA" ? { latitude: 24.7136, longitude: 46.6753 } : { latitude: 31.9539, longitude: 35.9106 };
    setEditingArea({ draft: { ...center, radiusMeters: 1000 }, label: "" });
  };

  const saveArea = async () => {
    if (!editingArea || savingAreaRef.current) return;
    const { latitude, longitude, radiusMeters } = editingArea.draft;
    if (latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180 || radiusMeters < 250 || radiusMeters > 10000) {
      Alert.alert(text.invalidArea);
      return;
    }

    savingAreaRef.current = true;
    setSavingArea(true);
    try {
      // Names are optional. Save the circle even if the location provider stalls.
      let lookupTimeout: ReturnType<typeof setTimeout> | undefined;
      const timeout = new Promise<string[]>((resolve) => {
        lookupTimeout = setTimeout(() => resolve([]), 2000);
      });
      const names = await Promise.race([collectAreaNames(latitude, longitude, radiusMeters), timeout])
        .finally(() => clearTimeout(lookupTimeout));
      const current = settingsRef.current;
      if (current.excludedAreas.length >= MAX_EXCLUDED_AREAS) {
        Alert.alert(text.areaLimit);
        return;
      }
      const created = createArea(latitude, longitude, radiusMeters, editingArea.label || `${text.areaName} ${current.excludedAreas.length + 1}`);
      const saved = persistSettings({ ...current, excludedAreas: [...current.excludedAreas, { ...created, names }] });
      setEditingArea(null);
      await saved;
    } catch {
      Alert.alert(text.saveFailed);
    } finally {
      savingAreaRef.current = false;
      setSavingArea(false);
    }
  };

  const removeArea = async (id: string) => {
    const current = settingsRef.current;
    await persistSettings({ ...current, excludedAreas: current.excludedAreas.filter((area) => area.id !== id) })
      .catch(() => Alert.alert(text.saveFailed));
  };

  if (!language || changingLanguage) {
    return <WelcomeScreen selected={languageDraft} onSelect={setLanguageDraft} onContinue={() => void continueWithLanguage()}
      onCancel={language ? () => setChangingLanguage(false) : undefined} />;
  }

  if (editingArea) {
    const preview: AreaCircle = { id: "new-area", label: editingArea.label, ...editingArea.draft };
    return <ScreenContainer containerClassName="bg-[#F1F6FC]" className="px-4 pt-3">
      <ScrollView contentContainerStyle={{ paddingBottom: 30 }}>
        <View style={rowBetween}><View><Text style={brand}>{text.excludeTitle}</Text><Text style={subtitle}>{text.excludeSubtitle}</Text></View><Pressable disabled={savingArea} onPress={() => setEditingArea(null)}><Text style={{ color: red, fontWeight: "800" }}>{text.cancel}</Text></Pressable></View>
        <View style={{ marginTop: 18 }}><AreaPicker key="new-exclusion" area={preview} region={settings.region} onChange={(point) => setEditingArea((current) => current ? { ...current, draft: point } : current)} /></View>
        <Text style={label}>{text.areaName}</Text>
        <TextInput value={editingArea.label} onChangeText={(label) => setEditingArea((current) => current ? { ...current, label } : current)} placeholder={text.areaExample} style={input} />
        <Pressable disabled={savingArea} onPress={saveArea} style={primaryButton}><Text style={primaryText}>{savingArea ? text.working : text.saveExcluded}</Text></Pressable>
      </ScrollView>
    </ScreenContainer>;
  }

  const serviceReady = hasNativeAcceptor && accessibility && connected;
  const serviceRunning = serviceReady && enabled;
  const needsSetup = hasNativeAcceptor && !serviceReady;
  return <ScreenContainer containerClassName="bg-[#F1F6FC]" className="px-5 pt-4">
    <ScrollView contentContainerStyle={{ paddingBottom: 32 }} keyboardShouldPersistTaps="handled" showsVerticalScrollIndicator={false}>
      <View style={[rowBetween, { marginBottom: 18, gap: 12 }]}>
        <Text style={brand}>HI Acceptor</Text>
        <Pressable accessibilityRole="button" onPress={() => { setLanguageDraft(language); setChangingLanguage(true); }} style={pill}>
          <Text style={linkText}>{languageNames[language]}</Text>
        </Pressable>
      </View>

      <View style={hero}>
        <Text style={{ color: "#CCDDF4", fontSize: 14, fontWeight: "600" }}>{DRIVER_APPS[settings.targetApp].label}</Text>
        <View style={{ flexDirection: "row", alignItems: "center", gap: 16, marginTop: 12 }}>
          <View importantForAccessibility="no-hide-descendants"
            style={[statusCircle, serviceRunning && { borderColor: "#76E5BC", backgroundColor: "#183F4E" }]}>
            <View style={[statusDot, { width: 16, height: 16, borderRadius: 8, backgroundColor: serviceRunning ? "#76E5BC" : "#A9BCD5" }]} />
          </View>
          <View accessibilityLiveRegion="polite" style={{ flex: 1, gap: 6 }}>
            <StatusLine active={serviceReady} label={serviceReady ? text.connected : text.disconnected} />
            <StatusLine active={serviceRunning} label={serviceRunning ? text.running : text.stopped} />
            {needsSetup && <Text style={{ color: "#CCDDF4", fontSize: 12 }}>{text.setupNeeded}</Text>}
          </View>
        </View>
        {serviceRunning && driverStatus && (
          <Text accessibilityLiveRegion="polite" style={{ color: "#CCDDF4", fontSize: 13, marginTop: 12 }}>{driverStatus}</Text>
        )}
        <Pressable accessibilityRole="button" accessibilityState={{ disabled: working }} disabled={working}
          onPress={() => void toggleAutomation()} style={[primaryButton, { marginTop: 17, backgroundColor: enabled ? "#A92C3A" : teal }]}>
          <Text style={primaryText}>{working ? text.working : enabled ? text.stop : needsSetup ? text.setup : text.start}</Text>
        </Pressable>
      </View>

      <View style={card}>
        <Text style={title}>{text.rideCriteria}</Text>
        <Text style={label}>{text.driverApp}</Text>
        <View style={{ flexDirection: "row", gap: 8 }}>
          {(["jeeny", "bolt"] as const).map((app) => <Choice key={app} label={DRIVER_APPS[app].label}
            selected={settings.targetApp === app} onPress={() => update("targetApp", app)} />)}
        </View>
        <View style={{ flexDirection: "row", gap: 10 }}>
          <View style={{ flex: 1 }}>
            <Text style={label}>{text.regionCurrency}</Text>
            <TextInput accessibilityLabel={text.regionCurrency} value={settings.currency} placeholder="SAR" autoCapitalize="characters" autoCorrect={false}
              maxLength={3} onChangeText={(value) => update("currency", value.toUpperCase().replace(/[^A-Z]/g, ""))} style={input} />
          </View>
          <View style={{ flex: 1 }}>
            <Field label={text.maxPickup} value={String(settings.maxPickupMinutes)} placeholder="5"
              onChange={(value) => update("maxPickupMinutes", Number(normalizeRuleNumber(value)) || 0)} />
          </View>
        </View>
        <View style={{ flexDirection: "row", gap: 10 }}>
          <View style={{ flex: 1 }}><Field label={text.minFare} value={settings.minFare ? String(settings.minFare) : ""} placeholder="0" onChange={(value) => update("minFare", Number(normalizeRuleNumber(value)) || 0)} /></View>
          <View style={{ flex: 1 }}><Field label={text.maxFare} value={settings.maxFare ? String(settings.maxFare) : ""} placeholder="0" onChange={(value) => update("maxFare", Number(normalizeRuleNumber(value)) || 0)} /></View>
        </View>
        <Pressable accessibilityRole="button" onPress={() => void save()} style={secondaryButton}>
          <Text accessibilityLiveRegion="polite" style={linkText}>{saved ? text.saved : text.saveRules}</Text>
        </Pressable>
      </View>

      <View style={card}>
        <View style={rowBetween}><Text style={title}>{text.exclude}</Text>
          <Text style={linkText}>{settings.excludedAreas.length}/{MAX_EXCLUDED_AREAS}</Text>
        </View>
        {settings.excludedAreas.length === 0 && <Text style={subtitle}>{text.excludeHelp}</Text>}
        {settings.excludedAreas.map((area) => (
          <View key={area.id} style={[rowBetween, areaRow]}>
            <View style={{ flex: 1 }}><Text style={{ color: ink, fontWeight: "700" }}>{area.label}</Text>
              <Text style={subtitle}>{area.radiusMeters >= 1000 ? `${area.radiusMeters / 1000} km` : `${area.radiusMeters} m`}</Text>
            </View>
            <Pressable accessibilityRole="button" onPress={() => void removeArea(area.id)} style={pill}>
              <Text style={{ color: red, fontWeight: "700" }}>{text.remove}</Text>
            </Pressable>
          </View>
        ))}
        {settings.excludedAreas.length < MAX_EXCLUDED_AREAS && (
          <Pressable accessibilityRole="button" disabled={savingArea} onPress={beginAddArea} style={secondaryButton}>
            <Text style={linkText}>{text.chooseExcluded}</Text>
          </Pressable>
        )}
      </View>

      <View style={[rowBetween, { flexWrap: "wrap", gap: 8 }]}>
        <Pressable accessibilityRole="button" onPress={() => router.push("/(tabs)/privacy")} style={pill}><Text style={linkText}>{text.privacy}</Text></Pressable>
        {hasNativeAcceptor && needsSetup && <Pressable accessibilityRole="button" onPress={() => void openAppSettings()} style={pill}><Text style={linkText}>{text.openSettings}</Text></Pressable>}
      </View>
    </ScrollView>
  </ScreenContainer>;
}

function StatusLine({ active, label }: { active: boolean; label: string }) {
  const color = active ? "#A7F2CB" : "#CCDDF4";
  return (
    <View style={{ flexDirection: "row", alignItems: "center", gap: 8 }}>
      <View style={[statusDot, { backgroundColor: color }]} />
      <Text style={{ color, fontSize: 17, fontWeight: "800", flexShrink: 1 }}>{label}</Text>
    </View>
  );
}

function WelcomeScreen({ selected, onSelect, onContinue, onCancel }: { selected: AppLanguage; onSelect: (language: AppLanguage) => void; onContinue: () => void; onCancel?: () => void }) {
  const text = translations[selected];
  return <ScreenContainer containerClassName="bg-[#F1F6FC]" className="px-5 pt-10">
    <ScrollView contentContainerStyle={{ flexGrow: 1, justifyContent: "center", paddingBottom: 28 }}>
      <Text style={brand}>HI Acceptor</Text>
      <Text style={[title, { marginTop: 24, marginBottom: 12 }]}>{text.chooseLanguage}</Text>
      <View style={{ gap: 8 }}>
        {(["en", "ar", "ur"] as AppLanguage[]).map((item) => <Choice key={item} label={languageNames[item]} selected={selected === item} onPress={() => onSelect(item)} />)}
      </View>
      <Pressable accessibilityRole="button" onPress={onContinue} style={[primaryButton, { marginTop: 20 }]}><Text style={primaryText}>{text.continue}</Text></Pressable>
      {onCancel && <Pressable accessibilityRole="button" onPress={onCancel} style={secondaryButton}><Text style={linkText}>{text.cancel}</Text></Pressable>}
    </ScrollView>
  </ScreenContainer>;
}

function Field({ label: fieldLabel, value, placeholder, onChange }: { label: string; value: string; placeholder: string; onChange: (value: string) => void }) {
  const [draft, setDraft] = useState<string | null>(null);
  return <View>
    <Text style={label}>{fieldLabel}</Text>
    <TextInput accessibilityLabel={fieldLabel} value={draft ?? value} placeholder={placeholder}
      onFocus={() => setDraft(value)} onBlur={() => setDraft(null)}
      onChangeText={(next) => { setDraft(next); onChange(next); }} keyboardType="decimal-pad" style={input} />
  </View>;
}

function Choice({ label: choiceLabel, selected, onPress }: { label: string; selected: boolean; onPress: () => void }) {
  return <Pressable accessibilityRole="button" accessibilityState={{ selected }} onPress={onPress}
    style={{ flexGrow: 1, flexBasis: 0, minHeight: 48, justifyContent: "center", borderWidth: 1, borderColor: selected ? teal : border, backgroundColor: selected ? "#E9F2FF" : "white", borderRadius: 12, padding: 10 }}>
    <Text style={{ color: selected ? tealDark : ink, fontSize: 14, fontWeight: "700", textAlign: "center" }}>{choiceLabel}</Text>
  </Pressable>;
}

const card = { backgroundColor: "white", borderRadius: 19, padding: 16, borderWidth: 1, borderColor: border, marginBottom: 12 } as const;
const brand = { color: ink, fontSize: 27, fontWeight: "900" as const, letterSpacing: -0.6 };
const subtitle = { color: muted, fontSize: 13, marginTop: 4, lineHeight: 18 };
const title = { color: ink, fontSize: 17, fontWeight: "900" as const };
const label = { color: muted, fontSize: 13, fontWeight: "700" as const, marginTop: 14, marginBottom: 6 };
const input = { borderWidth: 1, borderColor: border, borderRadius: 11, paddingHorizontal: 12, minHeight: 48, paddingVertical: 10, color: ink, fontSize: 15, backgroundColor: "white" } as const;
const rowBetween = { flexDirection: "row" as const, alignItems: "center" as const, justifyContent: "space-between" as const };
const areaRow = { borderWidth: 1, borderColor: border, borderRadius: 11, padding: 11, marginTop: 8 } as const;
const primaryButton = { backgroundColor: teal, borderRadius: 14, paddingVertical: 15, alignItems: "center" as const, marginBottom: 12 };
const secondaryButton = { borderWidth: 1, borderColor: teal, borderRadius: 12, paddingVertical: 13, alignItems: "center" as const, marginTop: 12 };
const primaryText = { color: "white", fontWeight: "900" as const, letterSpacing: 0.2 };
const hero = { backgroundColor: "#132C51", borderRadius: 24, padding: 18, marginBottom: 14 } as const;
const pill = { minHeight: 44, justifyContent: "center", paddingHorizontal: 10 } as const;
const linkText = { color: tealDark, fontSize: 14, fontWeight: "800" } as const;
const statusCircle = { width: 76, height: 76, borderRadius: 38, borderWidth: 3, borderColor: "#6681A6", backgroundColor: "#233E61", alignItems: "center", justifyContent: "center" } as const;
const statusDot = { width: 7, height: 7, borderRadius: 4 } as const;
