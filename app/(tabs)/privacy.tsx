import { useRouter } from "expo-router";
import { Pressable, ScrollView, Text, View } from "react-native";
import { ScreenContainer } from "@/components/screen-container";

export default function PrivacyScreen() {
  const router = useRouter();
  return (
    <ScreenContainer containerClassName="bg-[#F1F6FC]" className="px-5 pt-4">
      <ScrollView contentContainerStyle={{ paddingBottom: 32 }}>
        <Pressable accessibilityRole="button" onPress={() => router.replace("/")} style={{ alignSelf: "flex-start", minHeight: 44, justifyContent: "center" }}>
          <Text style={{ color: "#1558B8", fontWeight: "700" }}>Back to Home</Text>
        </Pressable>
        <Text style={{ color: "#142846", fontSize: 27, fontWeight: "800", marginBottom: 16 }}>Privacy &amp; access</Text>
        <Detail title="Driver app access">While running, HI Acceptor reads visible ride details in the driver app you select. It can tap Accept or Decline based on your rules. Tap Stop or turn off access in Android settings at any time.</Detail>
        <Detail title="Location and maps">The map uses OpenStreetMap. My location centers the map on you. If you use area rules, Android’s location provider may receive the destination name to check where it is.</Detail>
        <Detail title="Your data">Your rules and saved areas stay on your phone. HI Acceptor doesn’t send ride screen text to its own servers.</Detail>
      </ScrollView>
    </ScreenContainer>
  );
}

function Detail({ title, children }: { title: string; children: string }) {
  return <View style={{ backgroundColor: "white", borderRadius: 19, padding: 17, borderWidth: 1, borderColor: "#DBE5F1", marginBottom: 12 }}>
    <Text style={{ color: "#142846", fontSize: 16, fontWeight: "800" }}>{title}</Text>
    <Text style={{ color: "#526781", fontSize: 14, lineHeight: 21, marginTop: 6 }}>{children}</Text>
  </View>;
}
