package com.jarvis.assistant.live

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Builds Gemini Live functionDeclarations for all 16 screen and direct phone-control tools.
 */
object ToolDeclarations {

    fun buildFunctionDeclarations(): JsonArray {
        return JsonArray().apply {
            add(decl("inspect_screen", "Inspect labeled interactive elements on the current screen."))

            add(
                decl(
                    "see_screen",
                    "Capture an actual screenshot image of the current screen so you can visually see icons, photos, charts, or unlabeled buttons (Android 11+)."
                )
            )

            add(
                decl(
                    "end_call",
                    "End or decline the currently active or ringing audio/video call on WhatsApp, Messenger, Telegram, IMO, Instagram, or SIM."
                )
            )

            add(
                decl(
                    "read_notifications",
                    "Read the latest incoming notifications (WhatsApp, Messenger, SMS, or any app).",
                    props = mapOf(
                        "limit" to prop("integer", "Number of latest notifications to return (1..25)"),
                        "app_filter" to prop("string", "Optional app name or sender keyword filter")
                    )
                )
            )

            add(
                decl(
                    "set_reminder",
                    "Schedule a local notification reminder at a specific time or after X minutes.",
                    props = mapOf(
                        "message" to prop("string", "Reminder text"),
                        "minutes_from_now" to prop("integer", "Optional minutes from now"),
                        "hour" to prop("integer", "Optional hour 0..23"),
                        "minute" to prop("integer", "Optional minute 0..59")
                    ),
                    required = listOf("message")
                )
            )

            add(
                decl(
                    "open_camera",
                    "Open the camera app in back photo, front selfie, or video mode.",
                    props = mapOf(
                        "mode" to prop("string", "Camera mode", listOf("back", "front", "selfie", "video"))
                    )
                )
            )

            add(
                decl(
                    "share_file",
                    "Share a saved file from Downloads/Jarvis (PDF, DOCX, XLSX, CSV, TXT, etc.) via Android share sheet or directly to the exact app the user named.",
                    props = mapOf(
                        "filename" to prop("string", "Filename or keyword (leave empty for the latest saved Jarvis file)"),
                        "target_app" to prop("string", "Exact target app specified by user (e.g. whatsapp, whatsapp business, messenger, telegram, gmail, imo, instagram, drive)")
                    )
                )
            )

            add(
                decl(
                    "device_status",
                    "Get real-time battery percentage, charging state, Wi-Fi/Mobile network status, and free storage space."
                )
            )

            add(
                decl(
                    "reply_notification",
                    "Reply directly in the background to the latest matching WhatsApp, Messenger, Telegram, or SMS notification without opening the app.",
                    props = mapOf(
                        "sender_or_app" to prop("string", "Sender name or app name (e.g. 'Rafi' or 'whatsapp')"),
                        "reply_text" to prop("string", "Exact message text to send as a reply")
                    ),
                    required = listOf("sender_or_app", "reply_text")
                )
            )

            add(decl("read_clipboard", "Read the text currently copied in the phone clipboard."))

            add(
                decl(
                    "copy_to_clipboard",
                    "Copy text directly into the phone clipboard.",
                    props = mapOf("text" to prop("string", "Text to copy")),
                    required = listOf("text")
                )
            )

            add(
                decl(
                    "save_routine",
                    "Save a custom multi-step voice routine / macro (e.g. 'good morning' or 'night mode') so one command runs all steps.",
                    props = mapOf(
                        "name" to prop("string", "Routine name (e.g. 'good morning')"),
                        "instructions" to prop("string", "Exact steps to perform when this routine is run")
                    ),
                    required = listOf("name", "instructions")
                )
            )

            add(
                decl(
                    "run_routine",
                    "Load and execute a saved custom routine / macro by name.",
                    props = mapOf("name" to prop("string", "Routine name")),
                    required = listOf("name")
                )
            )

            add(decl("list_routines", "List all saved custom routines / macros."))

            add(
                decl(
                    "list_apps",
                    "List installed launcher apps on the phone (optionally filtered by a keyword).",
                    props = mapOf("query" to prop("string", "Optional keyword filter"))
                )
            )

            add(
                decl(
                    "find_file",
                    "Search Downloads folder for files matching a keyword (PDF, DOCX, XLSX, CSV, images, etc.).",
                    props = mapOf("query" to prop("string", "Optional filename keyword"))
                )
            )

            add(decl("export_memory", "Backup all Training Memory, Routines, Voice, Model, and Busy Call note to Downloads/Jarvis/jarvis_backup.json."))

            add(decl("import_memory", "Restore Training Memory, Routines, Voice, Model, and Busy Call note from Downloads/Jarvis/jarvis_backup.json."))

            add(
                decl(
                    "system_action",
                    "Perform a native Android system hardware action instantly: lock_screen, take_screenshot (saves real screenshot to Gallery), split_screen, power_dialog, or quick_settings.",
                    props = mapOf(
                        "action" to prop(
                            "string",
                            "System action to perform",
                            listOf("lock_screen", "take_screenshot", "split_screen", "power_dialog", "quick_settings")
                        )
                    ),
                    required = listOf("action")
                )
            )

            add(
                decl(
                    "daily_briefing",
                    "Gather a complete instant daily briefing: date/time, battery, network, storage, recent notifications, saved [CALL NOTE] summaries, and routine count. Combine with Google Search for weather and top news."
                )
            )

            add(
                decl(
                    "jarvis_status",
                    "Run a full self-diagnostic check of Jarvis permissions and settings (API key, Accessibility, Mic, Notification Access, Phone Call permission, Voice Lock, Busy Call Mode, AI model, voice, training notes, routines)."
                )
            )

            add(
                decl(
                    "play_on_youtube",
                    "Search directly inside YouTube app for a song or video so it can be played immediately.",
                    props = mapOf("query" to prop("string", "Song, video, or topic to search on YouTube")),
                    required = listOf("query")
                )
            )

            add(
                decl(
                    "search_web_page",
                    "Open a Google Search webpage in the browser ONLY when the user wants a web search (NEVER use this if the user specified a non-browser app like Facebook, TikTok, Instagram, Daraz, Maps, or Gemini).",
                    props = mapOf(
                        "query" to prop("string", "Search query"),
                        "browser_app" to prop("string", "Optional specific browser app if named by user (e.g. Chrome, Brave, Opera)")
                    ),
                    required = listOf("query")
                )
            )

            add(
                decl(
                    "focus_mode",
                    "Turn Focus/Privacy mode ON (mutes ring/notification sounds and optionally sets an end reminder) or OFF.",
                    props = mapOf(
                        "enabled" to prop("boolean", "True to enable focus mode, false to disable"),
                        "minutes" to prop("integer", "Optional duration in minutes")
                    ),
                    required = listOf("enabled")
                )
            )

            add(
                decl(
                    "live_camera_vision",
                    "Open the back camera so the user can point at an object, book page, math problem, or code, then call see_screen to analyze it."
                )
            )

            add(
                decl(
                    "create_workflow_json",
                    "Validate, pretty-print, and save an automation workflow or AI agent workflow (e.g. n8n, Make, Zapier, or custom multi-step agent) as a clean .json file in Downloads/Jarvis.",
                    props = mapOf(
                        "filename" to prop("string", "Workflow filename (e.g. auto_email_agent.json)"),
                        "workflow_json" to prop("string", "Complete valid JSON string representing the automation workflow (nodes, connections, triggers, actions, error handling)"),
                        "open_after_save" to prop("boolean", "Optional: open the saved JSON file immediately after saving")
                    ),
                    required = listOf("filename", "workflow_json")
                )
            )

            add(
                decl(
                    "tap",
                    "Tap or long-press an element from the latest inspect_screen list.",
                    props = mapOf(
                        "number" to prop("integer", "1-based element number from inspect_screen"),
                        "label" to prop("string", "Exact element label from inspect_screen"),
                        "mode" to prop("string", "tap or long_press", listOf("tap", "long_press")),
                        "user_confirmed" to prop("boolean", "True only after user confirms a risky action")
                    ),
                    required = listOf("number", "label")
                )
            )

            add(
                decl(
                    "type_text",
                    "Type text into an editable field from the latest inspect_screen list.",
                    props = mapOf(
                        "number" to prop("integer", "1-based element number"),
                        "label" to prop("string", "Exact element label"),
                        "text" to prop("string", "Text to type"),
                        "submit" to prop("boolean", "Whether to submit/enter after typing"),
                        "clear_first" to prop("boolean", "Whether to clear existing text first")
                    ),
                    required = listOf("number", "label", "text")
                )
            )

            add(
                decl(
                    "scroll",
                    "Scroll the current screen.",
                    props = mapOf(
                        "direction" to prop("string", "Scroll direction", listOf("down", "up", "left", "right")),
                        "amount" to prop("string", "step or page", listOf("step", "page"))
                    ),
                    required = listOf("direction")
                )
            )

            add(
                decl(
                    "press_key",
                    "Press a global navigation or IME key.",
                    props = mapOf(
                        "key" to prop(
                            "string",
                            "Key name",
                            listOf("back", "backward", "forward", "home", "recents", "notifications", "enter")
                        )
                    ),
                    required = listOf("key")
                )
            )

            add(
                decl(
                    "wait",
                    "Wait briefly for a loading screen to settle and inspect it again.",
                    props = mapOf(
                        "ms" to prop("integer", "Milliseconds to wait (200..2500)")
                    ),
                    required = listOf("ms")
                )
            )

            add(
                decl(
                    "open_app",
                    "Launch an installed app by its exact spoken name (English, Banglish, or Bengali). ALWAYS call this whenever the user specifies an app — NEVER tap Home Screen icons or substitute a different app.",
                    props = mapOf("app_name" to prop("string", "Exact app name spoken by the user (e.g. WhatsApp, Messenger, Gemini, Gallery, Facebook Lite, Imo)")),
                    required = listOf("app_name")
                )
            )

            add(
                decl(
                    "open_url",
                    "Open a web URL in a browser ONLY when the user asked for a website/link (NEVER use open_url as a shortcut when the user asked for an installed app like Facebook, Instagram, Gemini, TikTok, or Daraz).",
                    props = mapOf(
                        "url" to prop("string", "HTTP or HTTPS URL"),
                        "browser_app" to prop("string", "Optional specific browser app if named by user (e.g. Chrome, Brave, Opera)")
                    ),
                    required = listOf("url")
                )
            )

            add(
                decl(
                    "media_control",
                    "Control active media playback.",
                    props = mapOf(
                        "action" to prop(
                            "string",
                            "Media action",
                            listOf("play", "pause", "play_pause", "next", "previous", "stop")
                        )
                    ),
                    required = listOf("action")
                )
            )

            add(
                decl(
                    "set_volume",
                    "Set or adjust media volume.",
                    props = mapOf(
                        "percent" to prop("integer", "Target volume 0..100"),
                        "direction" to prop("string", "up, down, mute, or unmute")
                    )
                )
            )

            add(
                decl(
                    "device_setting",
                    "Open or toggle phone device settings such as Wi-Fi, mobile data, hotspot, Bluetooth, airplane mode, location/GPS, NFC, display/brightness, dark mode, auto-rotate, sound, battery saver, or quick settings.",
                    props = mapOf(
                        "setting" to prop(
                            "string",
                            "Setting name: wifi, mobile_data, hotspot, bluetooth, airplane, location, nfc, brightness, dark_mode, auto_rotate, sound, dnd, battery_saver, quick_settings, or settings"
                        ),
                        "state" to prop(
                            "string",
                            "Optional target state: on, off, or open",
                            listOf("on", "off", "open")
                        )
                    ),
                    required = listOf("setting")
                )
            )

            add(
                decl(
                    "set_flashlight",
                    "Turn the device flashlight on or off.",
                    props = mapOf("on" to prop("boolean", "True for on, false for off")),
                    required = listOf("on")
                )
            )

            add(
                decl(
                    "set_alarm",
                    "Set an alarm using the clock app.",
                    props = mapOf(
                        "hour" to prop("integer", "Hour 0..23"),
                        "minute" to prop("integer", "Minute 0..59"),
                        "label" to prop("string", "Optional alarm label")
                    ),
                    required = listOf("hour", "minute")
                )
            )

            add(
                decl(
                    "set_timer",
                    "Start a countdown timer.",
                    props = mapOf(
                        "seconds" to prop("integer", "Duration in seconds"),
                        "label" to prop("string", "Optional timer label")
                    ),
                    required = listOf("seconds")
                )
            )

            add(
                decl(
                    "answer_call",
                    "Immediately answer a ringing incoming audio or video call on WhatsApp, Messenger, Telegram, IMO, Instagram, or SIM (including heads-up call notifications)."
                )
            )

            add(
                decl(
                    "set_busy_call_mode",
                    "Enable or disable automatic incoming SIM call answering on speakerphone while the user is busy. Jarvis greets the caller, listens to understand what they need, replies from the caller's perspective, and saves a [CALL NOTE] summary.",
                    props = mapOf(
                        "enabled" to prop("boolean", "True to enable Busy Call Mode, false to turn it off"),
                        "note" to prop("string", "Optional short reason or callback time to tell callers (e.g. 'in a meeting until 8 PM')")
                    ),
                    required = listOf("enabled")
                )
            )

            add(
                decl(
                    "call_contact",
                    "Place a regular SIM cellular phone call ONLY. NEVER call this if the user specified an app like WhatsApp, Messenger, Imo, Telegram, or Instagram — for app calls, call open_app('<that app>') and tap the call button inside it.",
                    props = mapOf(
                        "name" to prop("string", "Contact name or phone number"),
                        "user_confirmed" to prop("boolean", "True after user confirms an uncalled contact")
                    ),
                    required = listOf("name")
                )
            )

            add(
                decl(
                    "translate_text",
                    "Translate text from one language to another in real-time (Bengali, English, Hindi, Arabic, Spanish, French, etc.)."
                    , props = mapOf(
                        "text" to prop("string", "Text to translate"),
                        "target_language" to prop("string", "Target language (e.g. bengali, english, hindi, arabic, spanish, french)"),
                        "source_language" to prop("string", "Optional source language (auto-detect if empty)")
                    ),
                    required = listOf("text", "target_language")
                )
            )

            add(
                decl(
                    "read_screen_aloud",
                    "Read the text content of the current screen aloud to the user (useful when user cannot look at screen)."
                )
            )

            add(
                decl(
                    "summarize_content",
                    "Summarize long text, notifications, articles, or documents into key points."
                    , props = mapOf(
                        "content" to prop("string", "Text content to summarize"),
                        "max_points" to prop("integer", "Optional max summary points (default 5)")
                    ),
                    required = listOf("content")
                )
            )

            add(
                decl(
                    "web_reader",
                    "Read the main text content of a webpage aloud to the user (fetches page, extracts text, reads it)."
                    , props = mapOf(
                        "url" to prop("string", "URL of the webpage to read"),
                        "max_chars" to prop("integer", "Optional max characters to read (default 3000)")
                    ),
                    required = listOf("url")
                )
            )
            add(
                decl(
                    "emergency_sos",
                    "Send emergency SOS message to emergency contact with location in critical situation."
                    , props = mapOf(
                        "message" to prop("string", "Emergency message to send"),
                        "contact_name" to prop("string", "Emergency contact name")
                    ),
                    required = listOf("message")
                )
            )

            add(
                decl(
                    "save_voice_note",
                    "Save a voice or text note to Downloads/Jarvis/Notes/ folder."
                    , props = mapOf(
                        "content" to prop("string", "Note content to save"),
                        "filename" to prop("string", "Optional filename for the note")
                    ),
                    required = listOf("content")
                )
            )

            add(
                decl(
                    "lock_app",
                    "Lock or unlock a specific app on the phone."
                    , props = mapOf(
                        "app_name" to prop("string", "Name of the app to lock/unlock"),
                        "lock" to prop("boolean", "True to lock, false to unlock")
                    ),
                    required = listOf("app_name", "lock")
                )
            )

            add(
                decl(
                    "battery_optimizer",
                    "Check battery status and suggest power saving optimizations."
                    , props = mapOf(
                        "action" to prop("string", "Action: check, optimize, or status")
                    )
                )
            )
            add(
                decl(
                    "create_file",
                    "Create a file (PDF, Word docx, Excel xlsx, CSV, TXT, MD, JSON, HTML, or any text file) and save it to the phone's Downloads/Jarvis folder.",
                    props = mapOf(
                        "format" to prop(
                            "string",
                            "File format/extension: pdf, docx, xlsx, csv, txt, md, json, html, or any other extension"
                        ),
                        "filename" to prop("string", "File name without path (e.g. monthly_budget.xlsx or report.pdf)"),
                        "title" to prop("string", "Optional document title or Excel sheet name"),
                        "content" to prop(
                            "string",
                            "Main text content for PDF, DOCX, TXT, MD, JSON, HTML, etc. Supports # headings and - bullets."
                        ),
                        "headers" to arrayProp(
                            "Optional column headers for Excel/CSV or a table inside PDF/DOCX",
                            prop("string", "Column header")
                        ),
                        "rows" to arrayProp(
                            "Optional 2D table rows for Excel/CSV or a table inside PDF/DOCX",
                            arrayProp("Row of cell values", prop("string", "Cell value"))
                        ),
                        "open_after_save" to prop(
                            "boolean",
                            "True to open the saved file immediately in a viewer app"
                        )
                    ),
                    required = listOf("format", "filename")
                )
            )

            add(
                decl(
                    "delete_file",
                    "Delete a saved file from Downloads/Jarvis (PDF, DOCX, XLSX, CSV, TXT, MD, JSON, HTML, etc.)."
                    , props = mapOf(
                        "filename" to prop("string", "Exact filename to delete"),
                        "user_confirmed" to prop("boolean", "True after user confirms deleting the file")
                    ),
                    required = listOf("filename")
                )
            )

            add(
                decl(
                    "remember_training",
                    "Permanently save a user preference, training rule, correction, or fact so Jarvis applies it in all future sessions.",
                    props = mapOf(
                        "note" to prop("string", "Concise rule, preference, correction, or fact to remember")
                    ),
                    required = listOf("note")
                )
            )

            add(
                decl(
                    "forget_training",
                    "Delete saved training notes matching a keyword or phrase.",
                    props = mapOf(
                        "query" to prop("string", "Keyword or phrase to match notes to remove")
                    ),
                    required = listOf("query")
                )
            )

            add(
                decl(
                    "set_model",
                    "Switch the active Gemini AI model used for live voice conversations.",
                    props = mapOf(
                        "model" to prop("string", "Gemini Live model ID (e.g. gemini-3.1-flash-live-preview)")
                    ),
                    required = listOf("model")
                )
            )

            add(
                decl(
                    "set_voice",
                    "Switch Jarvis's voice to one of the 8 built-in voices.",
                    props = mapOf(
                        "name" to prop(
                            "string",
                            "Voice name",
                            listOf("Aoede", "Charon", "Kore", "Fenrir", "Puck", "Leda", "Orus", "Zephyr")
                        )
                    ),
                    required = listOf("name")
                )
            )

            add(
                decl(
                    "leave_session",
                    "End the live session completely and immediately disconnect/release the microphone. Use when the user says to leave the live session, says goodbye, or says they will call Jarvis later when needed."
                )
            )

            add(
                decl(
                    "pause_jarvis",
                    "Enter quiet standby mode immediately so the user can talk freely with friends or others without Jarvis speaking or taking any actions. Jarvis stays completely silent until the user says 'Hey Jarvis'."
                )
            )

            add(
                decl(
                    "memory_remember",
                    "Save a fact, preference, contact alias ('Rahim bhai' -> 'Md. Abdur Rahim'), or important date into the encrypted on-device Memory Vault. Secrets are automatically blocked.",
                    props = mapOf(
                        "content" to prop("string", "Fact, preference, or note to remember"),
                        "category" to prop("string", "Optional category: profile, preference, contact_alias, location, date, routine, general"),
                        "alias_phrase" to prop("string", "Optional nickname/alias (e.g. 'Rahim bhai') when saving a contact alias"),
                        "canonical_contact" to prop("string", "Optional exact contact name that alias_phrase refers to")
                    ),
                    required = listOf("content")
                )
            )

            add(
                decl(
                    "memory_recall",
                    "Search the encrypted Memory Vault for stored facts, preferences, contact aliases, or past task episodes ('ki mone rekhecho?'). If empty, tell the user honestly you do not remember.",
                    props = mapOf(
                        "query" to prop("string", "Topic, person, or empty string to list summary by category")
                    )
                )
            )

            add(
                decl(
                    "memory_forget",
                    "Permanently delete a specific memory ('bhule jao <x>') or wipe all memories ('shob bhule jao', requires user_confirmed=true) with verified hard deletion.",
                    props = mapOf(
                        "query" to prop("string", "Keyword or memory to delete"),
                        "wipe_all" to prop("boolean", "True only when user asks to wipe everything ('shob bhule jao')"),
                        "user_confirmed" to prop("boolean", "True after user confirms wiping all memories")
                    )
                )
            )

            add(
                decl(
                    "memory_incognito",
                    "Pause (incognito=true) or resume (incognito=false) the Memory Vault. While paused, nothing is read or written.",
                    props = mapOf(
                        "paused" to prop("boolean", "True to enable incognito pause, false to resume memory")
                    ),
                    required = listOf("paused")
                )
            )

            add(
                decl(
                    "transfer_file",
                    "Safely resolve recipient (contacts + Bengali/English aliases) and file (existence, non-empty, size limit, sensitivity), enforce read-back confirmation, and launch targeted file share in the EXACT app requested.",
                    props = mapOf(
                        "recipient" to prop("string", "Recipient name, alias (e.g. 'Rahim bhai'), or phone/email"),
                        "filename" to prop("string", "Exact filename or stem in Downloads/Jarvis or Downloads"),
                        "target_app" to prop("string", "Exact target channel spoken by user: whatsapp, whatsapp business, telegram, messenger, gmail, imo, instagram, drive, bluetooth, or sms"),
                        "save_alias" to prop("string", "Optional alias phrase to save once recipient is confirmed"),
                        "user_confirmed" to prop("boolean", "True after user confirms 'Sending <file> to <recipient> on <app>?'")
                    ),
                    required = listOf("recipient", "filename", "target_app")
                )
            )

            add(
                decl(
                    "verify_file_delivery",
                    "Verify on the live screen that the open chat matches the recipient and displays the sent file bubble/indicator before claiming file delivery succeeded.",
                    props = mapOf(
                        "recipient" to prop("string", "Expected recipient name"),
                        "filename" to prop("string", "Expected filename"),
                        "target_app" to prop("string", "Target channel: whatsapp, telegram, messenger, gmail, bluetooth, or sms")
                    ),
                    required = listOf("recipient", "filename", "target_app")
                )
            )

            add(
                decl(
                    "transfer_history",
                    "Read the local metadata-only file transfer audit log (time, file, recipient, app, result).",
                    props = mapOf(
                        "limit" to prop("integer", "Max entries to return (1..20)")
                    )
                )
            )

            add(
                decl(
                    "diagnose_and_recover",
                    "Run the self-healing Recovery Engine on the current screen to classify popups, spinners, hidden targets, or wrong apps and apply the safest recovery step (or escalate logins/OTP/CAPTCHA/permissions).",
                    props = mapOf(
                        "expected_package" to prop("string", "Optional expected foreground app package"),
                        "target_label" to prop("string", "Optional target element label currently being searched for")
                    )
                )
            )

            add(
                decl(
                    "undo_last_action",
                    "Safely undo the last reversible UI action (back navigation or clearing an unsent draft). Never claims undo for already-sent messages."
                )
            )

            add(
                decl(
                    "export_diagnostics",
                    "Export the secret-redacted structured task observability log (plan, actions, screen hashes, recoveries, latency, audio underruns) to Downloads/Jarvis/jarvis_diagnostics.json."
                )
            )

            add(
                decl(
                    "generate_video",
                    "Generate a cinematic or animated video using Nano Banana Pro AI from a text prompt, description, or story script, and save it to Downloads/Jarvis/.",
                    props = mapOf(
                        "prompt" to prop("string", "Detailed video description, scene script, or visual style prompt"),
                        "duration_seconds" to prop("integer", "Optional duration in seconds (default 5, max 15)"),
                        "aspect_ratio" to prop("string", "Optional aspect ratio", listOf("16:9", "9:16", "1:1"))
                    ),
                    required = listOf("prompt")
                )
            )

            add(
                decl(
                    "task_done",
                    "Mark the multi-step phone task complete and reset the step budget.",
                    props = mapOf("summary" to prop("string", "Short plain-English summary")),
                    required = listOf("summary")
                )
            )

            add(
                decl(
                    "add_github_skill",
                    "Register a GitHub repository as an automation skill so Jarvis can fetch and execute its workflows, scripts, or agents.",
                    props = mapOf(
                        "skill_name" to prop("string", "Short name for this skill (e.g. email_bot, file_backup, web_scraper)"),
                        "repo_url" to prop("string", "Full GitHub repository URL (e.g. https://github.com/user/repo)")
                    ),
                    required = listOf("skill_name", "repo_url")
                )
            )

            add(
                decl(
                    "list_github_skills",
                    "List all registered GitHub automation skills and their repo URLs."
                )
            )

            add(
                decl(
                    "run_github_skill",
                    "Execute a registered GitHub automation skill by name. Jarvis fetches the repo, reads its automation/workflow files (JSON, YAML, Python, shell), and runs the steps using available phone tools.",
                    props = mapOf(
                        "skill_name" to prop("string", "Name of the registered skill to run"),
                        "input_data" to prop("string", "Optional input data or parameters to pass to the skill")
                    ),
                    required = listOf("skill_name")
                )
            )

            add(
                decl(
                    "remove_github_skill",
                    "Remove a registered GitHub automation skill by name.",
                    props = mapOf("skill_name" to prop("string", "Name of the skill to remove")),
                    required = listOf("skill_name")
                )
            )

            add(
                decl(
                    "touch_mode",
                    "Enable or disable Intruder / Touch Mode. When ON, if anyone touches or unlocks the phone while Jarvis is active, it silently captures a photo (front camera) and records a short video clip, then saves it to Downloads/Jarvis/Intruder/ AND the phone Gallery, and sends it to the owner. When OFF, stops monitoring.",
                    props = mapOf(
                        "enabled" to prop("boolean", "True to enable touch/intruder mode, false to disable it"),
                        "notify_owner" to prop("boolean", "True to send captured photo/video to owner via Telegram/WhatsApp (default true)")
                    ),
                    required = listOf("enabled")
                )
            )

            add(
                decl(
                    "intruder_capture",
                    "Manually trigger an intruder capture right now: take a front-camera photo and short video, save to Downloads/Jarvis/Intruder/ AND the phone Gallery, and optionally send to owner.",
                    props = mapOf(
                        "send_to_owner" to prop("boolean", "True to send captured media to owner (default true)")
                    )
                )
            )

            add(
                decl(
                    "navigate_to",
                    "Directly start Google Maps turn-by-turn directions/navigation from the user's current location to any destination place, address, or landmark.",
                    props = mapOf(
                        "destination" to prop("string", "Exact destination place, area, address, or landmark spoken by the user"),
                        "mode" to prop("string", "Travel mode", listOf("driving", "walking", "bicycling", "motorcycle", "transit"))
                    ),
                    required = listOf("destination")
                )
            )

            add(
                decl(
                    "send_email",
                    "Send a polished professional email with proper grammar, punctuation & language matching. Auto-detects Banglish/English/Bengali and polishes without changing meaning or names. [recipient] = email address, [subject] = email subject, [body] = email body text.",
                    props = mapOf(
                        "recipient" to prop("string", "Recipient email address"),
                        "subject" to prop("string", "Email subject line"),
                        "body" to prop("string", "Email body text (the exact message content the user specified)")
                    ),
                    required = listOf("recipient", "subject", "body")
                )
            )

            add(
                decl(
                    "open_gmail",
                    "Open Gmail so the user can check their inbox for new emails.",
                    props = emptyMap()
                )
            )

            add(
                decl(
                    "append_row_to_spreadsheet",
                    "Append a row of data to an existing spreadsheet file (CSV or XLSX) in Downloads/Jarvis folder. Creates the file if missing.",
                    props = mapOf(
                        "filename" to prop("string", "Spreadsheet filename, e.g. email_log.csv"),
                        "headers" to prop("string", "Column headers when creating a new file (comma-separated)"),
                        "row" to prop("string", "Data row values matching headers (comma-separated)")
                    ),
                    required = listOf("filename", "row")
                )
            )

            add(
                decl(
                    "list_jarvis_files",
                    "List all files saved in Downloads/Jarvis folder so the user can see their spreadsheets, PDFs, CSVs, etc.",
                    props = emptyMap()
                )
            )

            add(
                decl(
                    "convert_image",
                    "Convert an image file (jpg, jpeg, png, webp, bmp) in Downloads into another format: jpg, png, webp, or pdf. Saves result to Downloads/Jarvis.",
                    props = mapOf(
                        "filename" to prop("string", "Image filename or partial name in Downloads (leave blank for latest image)"),
                        "target_format" to prop("string", "Target format/extension", listOf("jpg", "png", "webp", "pdf")),
                        "quality" to prop("integer", "Optional compression quality 10-100 (default 92)")
                    ),
                    required = listOf("target_format")
                )
            )

            add(
                decl(
                    "read_spreadsheet_file",
                    "Read and show the content of a saved spreadsheet file (CSV/XLSX) from Downloads/Jarvis so the user can verify their input data.",
                    props = mapOf(
                        "filename" to prop("string", "Filename to read, e.g. email_log.csv")
                    ),
                    required = listOf("filename")
                )
            )

            add(
                decl(
                    "pick_file",
                    "Open the system file picker so the user can select/add any file from their device. Returns the chosen file path.",
                    props = emptyMap()
                )
            )

            add(
                decl(
                    "start_screen_monitor",
                    "Start continuous screen monitoring so Jarvis tracks screen changes and can see what app/screen is currently visible.",
                    props = emptyMap()
                )
            )

            add(
                decl(
                    "stop_screen_monitor",
                    "Stop continuous screen monitoring.",
                    props = emptyMap()
                )
            )

            add(
                decl(
                    "read_screen_state",
                    "Read the current screen state: package name, app title, open dialogs, permission prompts, keyboard state, and visible labels.",
                    props = emptyMap()
                )
            )

            add(
                decl(
                    "capture_screen_frame",
                    "Capture the current screen as a visual frame (Base64 JPEG) so Jarvis can see icons, images, and unlabeled UI elements.",
                    props = emptyMap()
                )
            )
        }.let { raw ->
            // Guarantee unique function names so Gemini Live never rejects setup with INVALID_ARGUMENT.
            val seen = HashSet<String>()
            val unique = JsonArray()
            for (el in raw) {
                val obj = el.asJsonObject
                val name = obj.get("name")?.asString.orEmpty()
                if (name.isNotEmpty() && seen.add(name)) {
                    unique.add(obj)
                }
            }
            unique
        }
    }

    private fun decl(
        name: String,
        description: String,
        props: Map<String, JsonObject> = emptyMap(),
        required: List<String> = emptyList()
    ): JsonObject {
        return JsonObject().apply {
            addProperty("name", name)
            addProperty("description", description)
            if (props.isNotEmpty()) {
                val params = JsonObject().apply {
                    addProperty("type", "object")
                    val propObj = JsonObject()
                    for ((k, v) in props) propObj.add(k, v)
                    add("properties", propObj)
                    if (required.isNotEmpty()) {
                        val reqArr = JsonArray()
                        required.forEach { reqArr.add(it) }
                        add("required", reqArr)
                    }
                }
                add("parameters", params)
            }

        }
    }

    private fun prop(
        type: String,
        description: String,
        enumValues: List<String>? = null
    ): JsonObject {
        return JsonObject().apply {
            addProperty("type", type)
            addProperty("description", description)
            if (!enumValues.isNullOrEmpty()) {
                val arr = JsonArray()
                enumValues.forEach { arr.add(it) }
                add("enum", arr)
            }
        }
    }

    private fun arrayProp(
        description: String,
        itemSchema: JsonObject
    ): JsonObject {
        return JsonObject().apply {
            addProperty("type", "array")
            addProperty("description", description)
            add("items", itemSchema)
        }
    }
}


