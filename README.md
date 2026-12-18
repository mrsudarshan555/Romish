# Roamies for Android (फोन के लिए Roamies)

Ken Kai के Roamies (AGPL-3.0) का फोन वर्ज़न। फ्रंटएंड वही है (`app/src/main/assets/www/` में `roamies/`, `panel/`, `onboarding/` जस के तस)। नया डिज़ाइन नहीं है।

## चलाना (Termux में, रेपो: github.com/mrsudarshan555/Romish)
```
pkg update -y && pkg install -y git nodejs
git clone https://github.com/mrsudarshan555/Romish.git
cd Romish
curl -L -o Roamies.apk https://github.com/mrsudarshan555/Romish/releases/download/latest/Roamies.apk
termux-open Roamies.apk
cd phone-bridge && ./start.sh
```
APK GitHub Actions से बनता है (रेपो पर पुश करो, `main` या `master` शाखा)। Termux को "Install unknown apps" की अनुमति दो।
ऐप खोलो, सारी अनुमतियाँ दो (दूसरे ऐप्स पर ड्रा, माइक, Accessibility, बैटरी), फिर Start दबाओ।

## क्या कैसे बना
- `RoamiesService.kt`: दूसरे ऐप्स के ऊपर Roamies का ओवरले। विंडो सिर्फ़ उतनी बड़ी जितना Roamies अभी बना रहा है। साथ में तैरता कंट्रोल (✦: 🎤 ⌨ 👁 ■ ⚙), माइक और दिमाग से लिंक।
- `HandsService.kt`: Accessibility से दूसरे ऐप को पढ़ना, टैप, टाइप, स्क्रॉल, ड्रैग और स्क्रीनशॉट। वही कमांड और JSON जो डेस्कटॉप का roamies-hands देता है।
- `PanelActivity.kt`: पैनल और सेटअप गाइड।
- `phone-bridge/bridge.mjs` (Termux): दिमाग (`sidecar/`) चलाता है और ऐप से localhost:8787 पर जुड़ता है। `hands-android.mjs` दिमाग के hands-कमांड ऐप तक पहुँचाता है।

## स्थिति (ईमानदारी से)
- **टेस्ट नहीं हुआ:** Kotlin कंपाइल नहीं हुआ, फोन पर कुछ चलाया नहीं गया, असली दिमाग Termux में चलाकर नहीं देखा गया।
- जो जाँचा गया: फ्रंटएंड ब्राउज़र में बिना एरर चला; `bridge.mjs` और `hands-android.mjs` नकली ऐप के साथ घूमकर सही चले।

## आगे का काम (क्रम से)
1. **पहला बिल्ड ठीक करो:** GitHub Actions का लॉग देखकर Kotlin की कंपाइल गलतियाँ सुधारो।
2. **असली दिमाग Termux में चलाओ:** `npm ci` चले, `process.platform` का "android" होना और `HYPRLAND_INSTANCE_SIGNATURE` वाला हैक काम करे। जो Linux/Hyprland कमांड (hyprctl, ydotool, xdg-open) कहीं बुलाई जाती हों, उन्हें फोन के हिसाब से बदलो।
3. **ओवरले जाँचो:** WebView 1x1 या छोटी विंडो में चलता रहे (रेंडर रुके तो पूरी स्क्रीन की विंडो + स्पर्श बॉक्स), टाइप करते समय कीबोर्ड, Roamie का उँगली/टैप से हिलना।
4. **Hands जाँचो:** स्क्रीनशॉट (Android 11+), टैप, टाइप, स्क्रॉल, `wm open`। दूसरे ऐप खोलना `xdg-open`/`am start` से।
5. **Wake word:** अभी नहीं है। लगातार SpeechRecognizer या छोटा हॉटवर्ड मॉडल।
6. **Accessibility बार-बार बंद होने की समस्या:** ऐप खुलने पर जाँच, बैटरी छूट, ज़रूरत पर दोबारा चालू करने का संदेश।
7. **दिमाग को ऐप से अपने-आप चलाना** (Termux:API या RUN_COMMAND), ताकि `./start.sh` हाथ से न चलाना पड़े।
8. **सुंदर बनाना:** ऐप आइकन, तैरते कंट्रोल का आकार, रिलीज़ साइनिंग।

---
## अगले सेशन के लिए प्रॉम्प्ट (यही कॉपी करके दे देना)

> मेरे साथ ज़िप `Romish.zip` है (Roamies का Android पोर्ट, AGPL-3.0)। पहले उसके `README.md` का "आगे का काम" पढ़ो। मुझे यह फोन पर पूरा चलता हुआ चाहिए: दूसरे ऐप्स पर ओवरले, दूसरे ऐप में क्लिक/टाइप, स्क्रीनशॉट, कंट्रोल बटन, और बाद में wake word। डिज़ाइन Roamies वाला ही रहे, अपना नया डिज़ाइन मत बनाओ। काम क्रम से करो: (1) Kotlin कंपाइल गलतियाँ ठीक करो (मैं GitHub Actions का लॉग दूँगा), (2) दिमाग Termux में चलाने की समस्याएँ, (3) ओवरले विंडो का व्यवहार, (4) hands की जाँच, (5) Accessibility का बार-बार बंद होना, (6) wake word। जवाब देवनागरी हिंदी में दो और कुछ भी बिना बताए टेस्ट हुआ मत बताना।
