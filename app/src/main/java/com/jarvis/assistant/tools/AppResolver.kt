package com.jarvis.assistant.tools

import com.jarvis.assistant.memory.TransliterationNormalizer
import java.util.Locale

/**
 * Deterministic, zero-misroute bilingual (Bengali / Banglish / English) Android app resolver.
 *
 * Eliminates every class of wrong-app launch:
 * 1. Exact package & exact ComponentName preservation (multi-launcher APKs like Google vs Gemini,
 *    or Phone vs Contacts in the same package, launch the exact matched activity, never the wrong default).
 * 2. Bengali script & inflected locative suffixes ("হোয়াটসঅ্যাপে", "মেসেঞ্জারে", "ইউটিউবে", "ইমোতে",
 *    "জেমিনিতে", "গ্যালারিতে", "WhatsApp e", "Messenger te") normalize cleanly to the exact app.
 * 3. No destructive alias overwrites ("Gallery" prefers real OEM Gallery over Google Photos;
 *    "File Manager" / "My Files" prefers the exact named app; "Messages" / "SMS" never opens Messenger).
 * 4. Vendor-prefixed queries ("Google Drive", "Google Meet", "Google Docs", "YouTube Studio",
 *    "Facebook Lite", "Messenger Lite") NEVER match the generic vendor app ("Google", "YouTube", "Facebook").
 * 5. No mid-word substring pollution ("imo" never matches "Simon"/"Mimo"; "Facebook" never matches
 *    third-party "Video Downloader for Facebook" ahead of official Meta packages).
 * 6. Missing apps return NotFound with close installed suggestions — NEVER guesses a random app.
 */
object AppResolver {

    data class InstalledApp(
        val packageName: String,
        val activityName: String = "",
        val label: String
    )

    sealed class Resolution {
        data class Matched(
            val app: InstalledApp,
            val canonicalKey: String,
            val acceptedForegroundPackages: Set<String>
        ) : Resolution()

        data class Ambiguous(
            val query: String,
            val candidates: List<InstalledApp>
        ) : Resolution()

        data class NotFound(
            val query: String,
            val suggestions: List<String> = emptyList()
        ) : Resolution()
    }

    private val PACKAGE_NAME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")

    private val LAUNCHER_PACKAGES: Set<String> = setOf(
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.realme.launcher",
        "com.vivo.launcher",
        "com.bbk.launcher2",
        "com.oneplus.launcher",
        "net.oneplus.launcher",
        "com.huawei.android.launcher",
        "com.hihonor.android.launcher",
        "com.transsion.hilauncher",
        "com.transsion.XOSLauncher",
        "com.transsion.itel.launcher",
        "com.motorola.launcher3",
        "com.nothing.launcher",
        "com.teslacoilsw.launcher",
        "com.microsoft.launcher",
        "bitpit.launcher",
        "ginlemon.flowerfree"
    )

    /**
     * System overlays/sheets/controllers that legitimately appear on top of a target app
     * during normal tasks (share sheet, file picker, IME, permission dialog, Custom Tabs).
     */
    private val ALLOWED_TRANSIENT_SYSTEM_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.intentresolver",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.documentsui",
        "com.android.documentsui",
        "com.android.providers.media.module",
        "com.google.android.providers.media.module",
        "com.android.mtp",
        "com.samsung.android.intentresolver",
        "com.miui.securitycenter"
    )

    /**
     * Distinct sub-product qualifiers that must NOT match when the user asked for the base app
     * (e.g. asking for "YouTube" must not open "YouTube Studio" or "YouTube Music"; asking for
     * "WhatsApp" when only "WhatsApp Business" exists is handled explicitly via package fallback,
     * never via random third-party "Status Saver for WhatsApp").
     */
    private val DISTINCT_SUBPRODUCT_WORDS: Set<String> = setOf(
        "studio", "music", "kids", "creator", "manager", "ads", "analytics",
        "authenticator", "wallpaper", "wallpapers", "keyboard", "saver", "downloader",
        "cleaner", "booster", "sticker", "stickers", "clone", "dual"
    )

    private val VENDOR_PREFIXES: List<String> = listOf(
        "google ", "samsung ", "xiaomi ", "mi ", "microsoft ", "meta ", "adobe ", "apple "
    )

    /**
     * Ordered official packages per canonical app key. Earlier entries have higher priority when multiple are installed.
     */
    val KNOWN_APP_PACKAGES: Map<String, List<String>> = mapOf(
        "whatsapp" to listOf("com.whatsapp"),
        "whatsapp business" to listOf("com.whatsapp.w4b"),
        "messenger" to listOf("com.facebook.orca", "com.facebook.mlite"),
        "messenger lite" to listOf("com.facebook.mlite"),
        "facebook" to listOf("com.facebook.katana", "com.facebook.wakizashi", "com.facebook.lite"),
        "facebook lite" to listOf("com.facebook.lite"),
        "instagram" to listOf("com.instagram.android", "com.instagram.lite"),
        "instagram lite" to listOf("com.instagram.lite"),
        "threads" to listOf("com.instagram.barcelona"),
        "telegram" to listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"),
        "imo" to listOf("com.imo.android.imoim", "com.imo.android.imoimhd", "com.imo.android.imoimlite", "com.imo.android.imoimbeta"),
        "imo hd" to listOf("com.imo.android.imoimhd", "com.imo.android.imoim"),
        "imo lite" to listOf("com.imo.android.imoimlite", "com.imo.android.imoim"),
        "tiktok" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go"),
        "tiktok lite" to listOf("com.zhiliaoapp.musically.go"),
        "youtube" to listOf("com.google.android.youtube"),
        "youtube music" to listOf("com.google.android.apps.youtube.music"),
        "youtube studio" to listOf("com.google.android.apps.youtube.creator"),
        "youtube kids" to listOf("com.google.android.apps.youtube.kids"),
        "gemini" to listOf("com.google.android.apps.bard"),
        "chatgpt" to listOf("com.openai.chatgpt"),
        "claude" to listOf("com.anthropic.claude"),
        "chrome" to listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev"),
        "browser" to listOf(
            "com.sec.android.app.sbrowser",
            "com.mi.globalbrowser",
            "com.android.browser",
            "com.heytap.browser",
            "com.coloros.browser",
            "com.vivo.browser",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.brave.browser",
            "org.mozilla.firefox",
            "com.android.chrome"
        ),
        "opera" to listOf("com.opera.browser", "com.opera.mini.native"),
        "brave" to listOf("com.brave.browser"),
        "firefox" to listOf("org.mozilla.firefox"),
        "gmail" to listOf("com.google.android.gm", "com.google.android.gm.lite"),
        "email" to listOf("com.google.android.gm", "com.microsoft.office.outlook", "com.samsung.android.email.provider"),
        "outlook" to listOf("com.microsoft.office.outlook"),
        "maps" to listOf("com.google.android.apps.maps", "com.google.android.apps.mapslite"),
        "gallery" to listOf(
            "com.sec.android.gallery3d",
            "com.miui.gallery",
            "com.coloros.gallery3d",
            "com.oplus.gallery3d",
            "com.vivo.gallery",
            "com.oneplus.gallery",
            "com.transsion.phoenix",
            "com.motorola.MotGallery2",
            "com.sonyericsson.album",
            "com.simplemobiletools.gallery.pro",
            "com.google.android.apps.photosgo",
            "com.google.android.apps.photos"
        ),
        "photos" to listOf("com.google.android.apps.photos", "com.google.android.apps.photosgo"),
        "play store" to listOf("com.android.vending"),
        "files" to listOf(
            "com.google.android.apps.nbu.files",
            "com.sec.android.app.myfiles",
            "com.mi.android.globalFileexplorer",
            "com.android.fileexplorer",
            "com.coloros.filemanager",
            "com.vivo.filemanager",
            "com.google.android.documentsui",
            "com.android.documentsui"
        ),
        "file manager" to listOf(
            "com.mi.android.globalFileexplorer",
            "com.android.fileexplorer",
            "com.coloros.filemanager",
            "com.vivo.filemanager",
            "com.sec.android.app.myfiles",
            "com.google.android.apps.nbu.files",
            "com.google.android.documentsui"
        ),
        "my files" to listOf(
            "com.sec.android.app.myfiles",
            "com.coloros.filemanager",
            "com.mi.android.globalFileexplorer",
            "com.google.android.apps.nbu.files"
        ),
        "settings" to listOf("com.android.settings"),
        "camera" to listOf(
            "com.sec.android.app.camera",
            "com.android.camera",
            "com.android.camera2",
            "com.google.android.GoogleCamera",
            "com.oppo.camera",
            "com.oplus.camera",
            "com.transsion.camera"
        ),
        "phone" to listOf(
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.android.dialer",
            "com.sh.smart.caller",
            "com.android.contacts"
        ),
        "contacts" to listOf(
            "com.google.android.contacts",
            "com.samsung.android.app.contacts",
            "com.android.contacts"
        ),
        "messages" to listOf(
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms"
        ),
        "calculator" to listOf(
            "com.google.android.calculator",
            "com.sec.android.app.popupcalculator",
            "com.miui.calculator",
            "com.coloros.calculator",
            "com.android.calculator2"
        ),
        "clock" to listOf(
            "com.google.android.deskclock",
            "com.sec.android.app.clockpackage",
            "com.android.deskclock"
        ),
        "calendar" to listOf(
            "com.google.android.calendar",
            "com.samsung.android.calendar",
            "com.android.calendar"
        ),
        "drive" to listOf("com.google.android.apps.docs"),
        "docs" to listOf("com.google.android.apps.docs.editors.docs"),
        "sheets" to listOf("com.google.android.apps.docs.editors.sheets"),
        "slides" to listOf("com.google.android.apps.docs.editors.slides"),
        "meet" to listOf("com.google.android.apps.tachyon", "com.google.android.apps.meetings"),
        "keep" to listOf("com.google.android.keep"),
        "notes" to listOf(
            "com.samsung.android.app.notes",
            "com.miui.notes",
            "com.coloros.note",
            "com.google.android.keep"
        ),
        "translate" to listOf("com.google.android.apps.translate"),
        "lens" to listOf("com.google.ar.lens"),
        "google" to listOf("com.google.android.googlequicksearchbox"),
        "snapchat" to listOf("com.snapchat.android"),
        "twitter" to listOf("com.twitter.android"),
        "linkedin" to listOf("com.linkedin.android"),
        "viber" to listOf("com.viber.voip"),
        "discord" to listOf("com.discord"),
        "spotify" to listOf("com.spotify.music", "com.spotify.lite"),
        "netflix" to listOf("com.netflix.mediaclient"),
        "zoom" to listOf("us.zoom.videomeetings"),
        "capcut" to listOf("com.lemon.lvoverseas"),
        "canva" to listOf("com.canva.editor"),
        "shareit" to listOf("com.lenovo.anyshare.gps"),
        "truecaller" to listOf("com.truecaller"),
        "daraz" to listOf("com.daraz.android"),
        "foodpanda" to listOf("com.global.foodpanda.android"),
        "pathao" to listOf("com.pathao.user"),
        "uber" to listOf("com.ubercab"),
        "mygp" to listOf("com.portonics.mygp"),
        "mybl" to listOf("com.arena.banglalinkmela.app"),
        "my robi" to listOf("net.omobio.robisc"),
        "my airtel" to listOf("net.omobio.airtelsc"),
        "toffee" to listOf("com.banglalink.toffee"),
        "pubg" to listOf("com.tencent.ig", "com.pubg.imobile", "com.pubg.newstate"),
        "free fire" to listOf("com.dts.freefireth", "com.dts.freefiremax"),
        "ludo king" to listOf("com.ludo.king"),
        "rail sheba" to listOf("com.cnsbd.railsheba")
    )

    /**
     * Maps Bengali script, Banglish spellings, and shorthand aliases to canonical keys.
     * Deliberately keeps distinct apps ("gallery" vs "photos", "file manager" vs "my files" vs "files",
     * "messages" vs "messenger", "facebook" vs "facebook lite") SEPARATE!
     */
    private val ALIAS_TO_CANONICAL: Map<String, String> = buildMap {
        fun register(canonical: String, vararg aliases: String) {
            put(canonical, canonical)
            put(collapseAlnum(canonical), canonical)
            for (a in aliases) {
                val lower = a.trim().lowercase(Locale.US)
                put(lower, canonical)
                val collapsed = collapseAlnum(lower)
                if (collapsed.length >= 2) put(collapsed, canonical)
                val latin = TransliterationNormalizer.transliterateBengaliToLatin(lower).trim()
                if (latin.isNotEmpty()) {
                    put(latin, canonical)
                    val latinCollapsed = collapseAlnum(latin)
                    if (latinCollapsed.length >= 2) put(latinCollapsed, canonical)
                }
            }
        }

        register("whatsapp", "wa", "whats app", "what's app", "watsapp", "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ", "ওয়াটসঅ্যাপ", "ওয়াটসঅ্যাপ", "হোয়াটস অ্যাপ")
        register("whatsapp business", "wa business", "wb", "whats app business", "হোয়াটসঅ্যাপ বিজনেস", "হোয়াটসঅ্যাপ বিজনেস")
        register("messenger", "fb messenger", "facebook messenger", "messanger", "মেসেঞ্জার", "ম্যাসেঞ্জার", "ফেসবুক মেসেঞ্জার")
        register("messenger lite", "fb messenger lite", "মেসেঞ্জার লাইট", "ম্যাসেঞ্জার লাইট")
        register("facebook", "fb", "face book", "ফেসবুক", "ফেইসবুক", "এফবি")
        register("facebook lite", "fb lite", "ফেসবুক লাইট", "ফেইসবুক লাইট", "এফবি লাইট")
        register("instagram", "ig", "insta", "ইনস্টাগ্রাম", "ইন্সটাগ্রাম", "ইন্সটা")
        register("instagram lite", "ig lite", "insta lite", "ইনস্টাগ্রাম লাইট")
        register("threads", "থ্রেডস")
        register("telegram", "tg", "টেলিগ্রাম")
        register("imo", "ইমো", "ইমু")
        register("imo hd", "ইমো এইচডি")
        register("imo lite", "ইমো লাইট")
        register("tiktok", "tik tok", "টিকটক", "টিক টক")
        register("tiktok lite", "tik tok lite", "টিকটক লাইট")
        register("youtube", "yt", "you tube", "ইউটিউব", "ইউটিউব অ্যাপ")
        register("youtube music", "yt music", "ইউটিউব মিউজিক")
        register("youtube studio", "yt studio", "ইউটিউব স্টুডিও")
        register("youtube kids", "yt kids", "ইউটিউব কিডস")
        register("gemini", "google gemini", "gemini ai", "bard", "জেমিনি", "গুগল জেমিনি")
        register("chatgpt", "chat gpt", "চ্যাটজিপিটি", "চ্যাট জিপিটি")
        register("claude", "claude ai", "ক্লড")
        register("chrome", "google chrome", "ক্রোম", "গুগল ক্রোম")
        register("browser", "web browser", "internet browser", "ব্রাউজার")
        register("opera", "opera mini", "অপেরা", "অপেরা মিনি")
        register("brave", "brave browser", "ব্রেভ")
        register("firefox", "ফায়ারফক্স")
        register("gmail", "google mail", "জিমেইল", "জিমেল", "গুগল মেইল")
        register("email", "mail", "e-mail", "ইমেইল", "মেইল")
        register("outlook", "microsoft outlook", "আউটলুক")
        register("maps", "map", "google maps", "google map", "ম্যাপ", "ম্যাপস", "গুগল ম্যাপ", "গুগল ম্যাপস")
        register("gallery", "album", "albums", "গ্যালারি", "গ্যালারী", "অ্যালবাম")
        register("photos", "google photos", "গুগল ফটোস", "ফটোস")
        register("play store", "playstore", "google play", "google play store", "প্লে স্টোর", "গুগল প্লে", "গুগল প্লে স্টোর")
        register("file manager", "ফাইল ম্যানেজার")
        register("my files", "samsung my files", "মাই ফাইলস")
        register("files", "google files", "files by google", "downloads", "ফাইলস", "ডাউনলোডস")
        register("settings", "setting", "phone settings", "সেটিংস", "সেটিং")
        register("camera", "ক্যামেরা")
        register("phone", "dialer", "dialler", "phone dialer", "ফোন", "ডায়ালার", "ডায়ালার", "ফোন ডায়ালার")
        register("contacts", "contact", "phonebook", "address book", "কন্টাক্টস", "কন্টাক্ট", "ফোনবুক")
        register("messages", "sms", "text messages", "google messages", "মেসেজ", "মেসেজেস", "এসএমএস")
        register("calculator", "calc", "ক্যালকুলেটর")
        register("clock", "alarm clock", "ঘড়ি", "ক্লক")
        register("calendar", "google calendar", "ক্যালেন্ডার")
        register("drive", "google drive", "গুগল ড্রাইভ", "ড্রাইভ")
        register("docs", "google docs", "গুগল ডকস", "ডকস")
        register("sheets", "google sheets", "গুগল শিটস", "শিটস")
        register("slides", "google slides", "গুগল স্লাইডস")
        register("meet", "google meet", "গুগল মিট", "মিট")
        register("keep", "google keep", "keep notes", "গুগল কিপ", "কিপ")
        register("notes", "note", "নোটস", "নোট")
        register("translate", "google translate", "গুগল ট্রান্সলেট", "ট্রান্সলেট")
        register("lens", "google lens", "গুগল লেন্স")
        register("google", "google search", "google app", "গুগল")
        register("snapchat", "snap", "স্ন্যাপচ্যাট")
        register("twitter", "x", "x twitter", "টুইটার", "এক্স")
        register("linkedin", "লিঙ্কডইন")
        register("viber", "ভাইবার")
        register("discord", "ডিসকর্ড")
        register("spotify", "স্পটিফাই")
        register("netflix", "নেটফ্লিক্স")
        register("zoom", "zoom workplace", "জুম")
        register("capcut", "cap cut", "ক্যাপকাট")
        register("canva", "ক্যানভা")
        register("shareit", "share it", "শেয়ারইট", "শেয়ারইট")
        register("truecaller", "true caller", "ট্রুকলার")
        register("daraz", "দারাজ")
        register("foodpanda", "food panda", "ফুডপান্ডা")
        register("pathao", "পাঠাও")
        register("uber", "উবার")
        register("mygp", "my gp", "মাইজিপি", "মাই জিপি")
        register("mybl", "my bl", "my banglalink", "মাইবিএল", "মাই বাংলালিংক")
        register("my robi", "myrobi", "মাই রবি")
        register("my airtel", "myairtel", "মাই এয়ারটেল", "মাই এয়ারটেল")
        register("toffee", "টফি")
        register("pubg", "pubg mobile", "bgmi", "পাবজি")
        register("free fire", "free fire max", "ফ্রি ফায়ার", "ফ্রি ফায়ার")
        register("ludo king", "লুডু কিং", "লুডো কিং")
        register("rail sheba", "railsheba", "রেল সেবা")
    }

    fun isLauncherPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return false
        return pkg in LAUNCHER_PACKAGES ||
            (pkg.contains("launcher") && !pkg.contains("game"))
    }

    fun isAllowedTransientSystemPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.US)
        if (pkg.isEmpty()) return true
        return pkg in ALLOWED_TRANSIENT_SYSTEM_PACKAGES ||
            pkg.contains("inputmethod") ||
            pkg.contains("keyboard") ||
            pkg.contains("permissioncontroller") ||
            pkg.contains("intentresolver")
    }

    /**
     * Resolves an arbitrary user/LLM app query (English, Bengali, Banglish, or package name)
     * against the device's installed launcher activities without guessing or substring misrouting.
     */
    fun resolve(rawQuery: String, installedApps: List<InstalledApp>): Resolution {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return Resolution.NotFound(rawQuery)

        // Tier 0: Exact Android package name (e.g. "com.google.android.gm" from RecoveryEngine or LLM)
        // Checked FIRST so dots never trigger word-boundary matches against "Google" or "Android"!
        if (PACKAGE_NAME_REGEX.matches(trimmed)) {
            val byPkg = installedApps.firstOrNull { it.packageName.equals(trimmed, ignoreCase = true) }
            return if (byPkg != null) {
                matched(byPkg, byPkg.label.lowercase(Locale.US))
            } else {
                Resolution.NotFound(trimmed)
            }
        }

        val cleanedVariants = buildCleanedQueryVariants(trimmed)
        val primaryCleaned = cleanedVariants.firstOrNull().orEmpty().ifBlank { trimmed.lowercase(Locale.US) }
        val canonical = cleanedVariants.firstNotNullOfOrNull { variant ->
            ALIAS_TO_CANONICAL[variant] ?: ALIAS_TO_CANONICAL[collapseAlnum(variant)]
        } ?: primaryCleaned

        val preferredPkgs = KNOWN_APP_PACKAGES[canonical].orEmpty()

        // Tier 1: Exact label match on the user's own cleaned phrase BEFORE alias folding
        // (ensures "Gallery" matches an installed "Gallery" app, "File Manager" matches "File Manager",
        // "My Files" matches "My Files", and "Gemini" matches the "Gemini" activity even inside googlequicksearchbox).
        for (variant in cleanedVariants) {
            val exactLabelMatches = installedApps.filter { app ->
                app.label.trim().equals(variant, ignoreCase = true) ||
                    TransliterationNormalizer.transliterateBengaliToLatin(app.label).trim().equals(variant, ignoreCase = true)
            }
            pickBestAmongExactMatches(exactLabelMatches, preferredPkgs)?.let {
                return matched(it, canonical)
            }
        }

        // Special guard for "gallery": prefer any installed app whose label contains whole-word "Gallery"
        // or OEM Gallery packages BEFORE falling back to Google Photos.
        if (canonical == "gallery") {
            val nonPhotosGalleryPkgs = preferredPkgs.filterNot { it == "com.google.android.apps.photos" }
            findByOrderedPackages(installedApps, nonPhotosGalleryPkgs, canonical)?.let {
                return matched(it, canonical)
            }
            installedApps.firstOrNull { app ->
                containsWholeWord(app.label, "gallery") && !hasUnrequestedSubproduct(app.label, canonical)
            }?.let { return matched(it, canonical) }
        }

        // Tier 2: Official package priority table for the resolved canonical app key
        // (prevents "Facebook" -> "Video Downloader for Facebook" when Meta's "Lite" is installed,
        // and resolves "Google Drive" -> Drive, "Google Meet" -> Meet, "YouTube Studio" -> Studio!).
        findByOrderedPackages(installedApps, preferredPkgs, canonical)?.let {
            return matched(it, canonical)
        }
        // Only if primary WhatsApp isn't installed and user said "WhatsApp", allow WhatsApp Business if installed.
        if (canonical == "whatsapp") {
            findByOrderedPackages(installedApps, listOf("com.whatsapp.w4b"), canonical)?.let {
                return matched(it, canonical)
            }
        }

        // Tier 3: Exact canonical label or collapsed-alphanumeric label match ("TikTok" == "tik tok", "CapCut" == "cap cut")
        val canonicalCollapsed = collapseAlnum(canonical)
        val exactCanonicalMatches = installedApps.filter { app ->
            app.label.trim().equals(canonical, ignoreCase = true) ||
                (canonicalCollapsed.length >= 2 && collapseAlnum(app.label) == canonicalCollapsed) ||
                (canonicalCollapsed.length >= 3 &&
                    collapseAlnum(TransliterationNormalizer.transliterateBengaliToLatin(app.label)) == canonicalCollapsed)
        }
        pickBestAmongExactMatches(exactCanonicalMatches, preferredPkgs)?.let {
            return matched(it, canonical)
        }

        // Tier 4: Vendor-prefix stripped exact match ("Google Classroom" -> "Classroom", "Microsoft Teams" -> "Teams")
        // Matches ONLY the specific product tail — NEVER the vendor prefix ("Google", "Microsoft", "Samsung")!
        for (variant in (listOf(canonical) + cleanedVariants).distinct()) {
            val tail = stripVendorPrefix(variant)
            if (tail != null && tail.length >= 3) {
                val tailMatches = installedApps.filter { app ->
                    app.label.trim().equals(tail, ignoreCase = true) ||
                        collapseAlnum(app.label) == collapseAlnum(tail)
                }
                pickBestAmongExactMatches(tailMatches, preferredPkgs)?.let {
                    return matched(it, canonical)
                }
            }
        }

        // Tier 5: Whole-word leading prefix match ("imo" -> "imo-International Calls & Chat" or "imo HD"),
        // rejecting mid-word substrings ("Simon", "Mimo"), suffix wrappers ("Status Saver for WhatsApp"),
        // and unrequested distinct sub-products ("YouTube" -> "YouTube Studio" / "YouTube Music").
        val prefixQueries = (listOf(canonical) + cleanedVariants).distinct().filter { it.length >= 3 }
        val prefixCandidates = installedApps.filter { app ->
            val lbl = app.label.trim()
            val startsWithWholeWord = prefixQueries.any { q ->
                Regex("""^${Regex.escape(q)}([\s\-:_]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(lbl)
            }
            startsWithWholeWord && !hasUnrequestedSubproduct(lbl, canonical)
        }
        if (prefixCandidates.size == 1) {
            return matched(prefixCandidates[0], canonical)
        } else if (prefixCandidates.size > 1) {
            // Prefer exact shortest official-looking base app if one clearly dominates, else ask user.
            val sorted = prefixCandidates.sortedBy { it.label.length }
            if (sorted[0].label.length + 4 < sorted[1].label.length) {
                return matched(sorted[0], canonical)
            }
            return Resolution.Ambiguous(trimmed, sorted.take(4))
        }

        // Tier 6: High-confidence phonetic/transliteration match (>= 0.88, or >= 0.82 with >= 0.12 margin)
        // across full app name (handles Bengali/Banglish local apps like "চালডালে" -> "Chaldal", "রকমারি" -> "Rokomari").
        val candidateQueries = (cleanedVariants + canonical).distinct().filter { it.length >= 3 }
        val fuzzyScored = installedApps
            .mapNotNull { app ->
                if (hasUnrequestedSubproduct(app.label, canonical)) return@mapNotNull null
                val lLen = TransliterationNormalizer.transliterateBengaliToLatin(app.label).trim().length
                if (lLen < 3) return@mapNotNull null
                var bestSim = 0f
                var bestRatioOk = false
                for (q in candidateQueries) {
                    val qLen = TransliterationNormalizer.transliterateBengaliToLatin(q).trim().length
                    val ratio = if (maxOf(qLen, lLen) > 0) minOf(qLen, lLen).toFloat() / maxOf(qLen, lLen) else 0f
                    if (qLen >= 3 && ratio >= 0.65f) {
                        val sim = TransliterationNormalizer.nameSimilarity(q, app.label)
                        if (sim > bestSim) {
                            bestSim = sim
                            bestRatioOk = true
                        }
                    }
                }
                if (bestRatioOk && bestSim >= 0.82f) app to bestSim else null
            }
            .sortedByDescending { it.second }

        if (fuzzyScored.isNotEmpty()) {
            val top = fuzzyScored[0]
            val runnerUpSim = fuzzyScored.getOrNull(1)?.second ?: 0f
            if (top.second >= 0.88f || (top.second >= 0.82f && top.second - runnerUpSim >= 0.12f)) {
                if (fuzzyScored.size >= 2 && top.second - runnerUpSim < 0.04f &&
                    !top.first.packageName.equals(fuzzyScored[1].first.packageName, ignoreCase = true)
                ) {
                    return Resolution.Ambiguous(trimmed, fuzzyScored.take(4).map { it.first })
                }
                return matched(top.first, canonical)
            }
        }

        // Not found: surface close suggestions so Jarvis informs the user honestly instead of opening a wrong app!
        val suggestions = installedApps
            .map { app -> app.label to TransliterationNormalizer.nameSimilarity(canonical, app.label) }
            .filter { (_, s) -> s >= 0.58f }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(4)

        return Resolution.NotFound(trimmed, suggestions)
    }

    /**
     * Produces cleaned query variants by stripping command verbs, "app"/"অ্যাপ", and
     * Bengali/Banglish locative suffixes ("-এ", "-তে", " e", " te") without corrupting base words.
     */
    fun buildCleanedQueryVariants(raw: String): List<String> {
        val out = LinkedHashSet<String>(8)
        var s = raw.trim()
            .replace(Regex("""["'`“”‘’]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

        val lower = s.lowercase(Locale.US)
        for (prefix in listOf("open ", "launch ", "start ", "go to ", "goto ", "run ")) {
            if (lower.startsWith(prefix) && s.length > prefix.length + 1) {
                s = s.substring(prefix.length).trim()
                break
            }
        }

        // Keep pre-stripped phrase first so brand names containing "App" ("What's App", "হোয়াটস অ্যাপ") match directly!
        val unstrippedLower = s.lowercase(Locale.US)
        if (unstrippedLower.isNotEmpty()) out.add(unstrippedLower)

        // Strip trailing generic nouns & separate Bengali/Banglish particles (up to 2 passes, e.g. "WhatsApp app e")
        var stripped = s
        repeat(2) {
            stripped = stripTrailingAppParticles(stripped)
        }
        val baseLower = stripped.lowercase(Locale.US)
        if (baseLower.isNotEmpty()) out.add(baseLower)

        // Handle attached Bengali inflected suffixes:
        // e.g. "হোয়াটসঅ্যাপে" -> "হোয়াটসঅ্যাপ", "মেসেঞ্জারে" -> "মেসেঞ্জার", "ইউটিউবে" -> "ইউটিউব",
        // "ইমোতে" -> "ইমো", "জেমিনিতে" -> "জেমিনি", "গ্যালারিতে" -> "গ্যালারি", "চালডালে" -> "চালডাল"
        for (bnSuffix in listOf("অ্যাপে", "অ্যাপ", "তে", "কে", "ের", "টা", "টি", "য়", "য়")) {
            if (baseLower.endsWith(bnSuffix) && baseLower.length > bnSuffix.length + 1) {
                out.add(baseLower.removeSuffix(bnSuffix).trim())
            }
        }
        // Attached Bengali "-এ" vowel sign ('ে' = \u09C7) at end of word BEFORE Latin transliteration
        val preVowelSnapshot = out.toList()
        for (candidate in preVowelSnapshot) {
            if (candidate.endsWith('\u09C7') && candidate.length >= 4) {
                out.add(candidate.dropLast(1).trim())
            }
        }

        // Now transliterate every variant (including vowel-stripped stems!) to Latin
        val allBengaliAndRaw = out.toList()
        for (candidate in allBengaliAndRaw) {
            val latin = TransliterationNormalizer.transliterateBengaliToLatin(candidate)
                .lowercase(Locale.US)
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (latin.isNotEmpty()) {
                out.add(latin)
                val latinStripped = stripTrailingAppParticles(latin)
                if (latinStripped.isNotEmpty()) out.add(latinStripped)
            }
        }

        return out.filter { it.isNotBlank() }
    }

    private fun stripTrailingAppParticles(input: String): String {
        var cur = input.trim()
        val nounSuffixes = listOf(
            " application", " app", " apps", " apk",
            " অ্যাপে", " অ্যাপস", " অ্যাপটা", " অ্যাপ"
        )
        val particleSuffixes = listOf(
            " এ", " তে", " কে", " য়", " য়", " এর", " টা",
            " te", " ke", " er", " ta", " e"
        )
        val low = cur.lowercase(Locale.US)
        for (suf in nounSuffixes) {
            if (low.endsWith(suf) && cur.length >= suf.length + 1) {
                return cur.dropLast(suf.length).trim()
            }
        }
        for (suf in particleSuffixes) {
            if (low.endsWith(suf) && cur.length >= suf.length + 2) {
                return cur.dropLast(suf.length).trim()
            }
        }
        return cur
    }

    private fun findByOrderedPackages(
        installedApps: List<InstalledApp>,
        orderedPackages: List<String>,
        canonical: String
    ): InstalledApp? {
        for (pkg in orderedPackages) {
            val pkgMatches = installedApps.filter { it.packageName.equals(pkg, ignoreCase = true) }
            if (pkgMatches.isNotEmpty()) {
                // If one package exposes multiple launcher icons (e.g. googlequicksearchbox exposing
                // "Google" and "Gemini", or com.android.contacts exposing "Phone" and "Contacts"),
                // pick the icon whose label matches `canonical`!
                pkgMatches.firstOrNull { it.label.trim().equals(canonical, ignoreCase = true) }?.let { return it }
                pkgMatches.firstOrNull { containsWholeWord(it.label, canonical) }?.let { return it }
                // Guard: do NOT pick googlequicksearchbox's "Google" activity when canonical is "gemini"!
                if (canonical == "gemini" && pkg == "com.google.android.googlequicksearchbox") {
                    continue
                }
                return pkgMatches.first()
            }
        }
        return null
    }

    private fun pickBestAmongExactMatches(
        matches: List<InstalledApp>,
        preferredPkgs: List<String>
    ): InstalledApp? {
        if (matches.isEmpty()) return null
        if (matches.size == 1) return matches[0]
        for (pkg in preferredPkgs) {
            matches.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }?.let { return it }
        }
        return matches.first()
    }

    private fun stripVendorPrefix(query: String): String? {
        val low = query.trim().lowercase(Locale.US)
        for (prefix in VENDOR_PREFIXES) {
            if (low.startsWith(prefix) && low.length > prefix.length + 2) {
                return low.removePrefix(prefix).trim()
            }
        }
        return null
    }

    private fun containsWholeWord(text: String, word: String): Boolean {
        if (word.isBlank()) return false
        return Regex("""\b${Regex.escape(word.trim())}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    private fun hasUnrequestedSubproduct(appLabel: String, requestedCanonical: String): Boolean {
        val reqWords = requestedCanonical.lowercase(Locale.US).split(Regex("""\s+""")).toSet()
        val labelWords = appLabel.lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .split(Regex("""\s+"""))
            .filter { it.isNotBlank() }
        // Also reject "for <App>" third-party wrappers (e.g. "Status Saver for WhatsApp", "Downloader for Facebook")
        if (labelWords.contains("for") && !reqWords.contains("for")) {
            return true
        }
        return labelWords.any { w -> w in DISTINCT_SUBPRODUCT_WORDS && w !in reqWords }
    }

    private fun matched(app: InstalledApp, canonicalKey: String): Resolution.Matched {
        val accepted = LinkedHashSet<String>(4)
        accepted.add(app.packageName)
        // Google Gemini (`com.google.android.apps.bard`) delegates its live UI window to
        // `com.google.android.googlequicksearchbox` immediately upon opening.
        if (app.packageName.equals("com.google.android.apps.bard", ignoreCase = true) || canonicalKey == "gemini") {
            accepted.add("com.google.android.apps.bard")
            accepted.add("com.google.android.googlequicksearchbox")
        }
        // Contacts & Dialer sometimes hand off across OEM dialer/incallui packages.
        if (canonicalKey == "phone" || canonicalKey == "contacts") {
            accepted.addAll(KNOWN_APP_PACKAGES["phone"].orEmpty())
            accepted.addAll(KNOWN_APP_PACKAGES["contacts"].orEmpty())
        }
        return Resolution.Matched(
            app = app,
            canonicalKey = canonicalKey,
            acceptedForegroundPackages = accepted
        )
    }

    private fun collapseAlnum(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase(Locale.US)) {
            if (ch.isLetterOrDigit() || ch.code in 0x0980..0x09FF) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}
