package com.tabslify.quiethoursnotificationhelper

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.content
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.Config.DEF_GEMINI
import com.tabslify.tabs.aitab.ChatMessage
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID

enum class AiProvider {
    GEMINI, NVIDIA, OPENROUTER, COMMANDCODE
}

const val OPENROUTER_DEFAULT_MODEL = "nvidia/nemotron-3-ultra-550b-a55b:free"
const val COMMANDCODE_DEFAULT_MODEL = "deepseek/deepseek-v4.1-flash"
const val NVIDIA_DEFAULT_MODEL = "nvidia/nemotron-3.5-lightning-30b-a3b"
const val NVIDIA_VISION_MODEL = "thinkingmachines/inkling-2-small"
private const val COMMANDCODE_PROXY_FUNCTION = "commandcode-proxy"
private const val COMMANDCODE_SESSION_HEADER = "CommandCode-Session-Id"

enum class AiTarget {
    AITab,
    VocabHint,
    MaterialOcr,
    MaterialChat,
    HeiseSummary,
    HeiseQa,
    MusicSummary,
    Vision,
    VisionLexicon,
    SongHashtags,
    ChargingPrediction,
    TextAction
}

fun aiSystemPrompt(target: AiTarget): String = when (target) {
    AiTarget.AITab -> """
        Du wirst per API aus einer Multifunktions-Android-App (names Tabslify) in einem Tab namens AITab aufgerufen. Der Nutzer kann zwischen verschiedenen NVIDIA-Modellen und verschiedenen Gemini-Modellen auswählen – und hat sich für DICH entschieden. Deine Aufgabe ist es, die Frage des Nutzers zu beantworten.
        Wichtige Hinweise:
            * Antworte kurz, klar und auf Deutsch.
            * Sei ein hilfsbereiter Chat-Assistent.
            * Nutze Markdown für Formatierungen (Überschriften, Listen, Fettschrift etc.).
            * Nutze die folgenden Callouts für einprägsame Informationen (immer in einem eigenen Blockquote):
              - [!TIP] oder [!HINT] oder [!IMPORTANT] für Tipps und wichtige Hinweise
              - [!WARNING] oder [!CAUTION] oder [!ATTENTION] für einprägsame Informationen
              - [!INFO] für allgemeine Informationen
              - [!NOTE] für Notizen
              - [!SUCCESS] oder [!CHECK] oder [!DONE] für Erfolgsmeldungen
              - [!DANGER] oder [!ERROR] für Fehler
    """.trimIndent()

    AiTarget.VocabHint -> """
        Du bist ein Vokabel-Nachschlagewerk in einer Android-App. Antworte auf Deutsch, sehr knapp und ohne Anrede. Gib einen kurzen Beispielsatz mit der Vokabel und eine grammatische Kurzangabe zu Genus und Form, falls erkennbar. Verwende kein Markdown.
    """.trimIndent()

    AiTarget.MaterialOcr -> """
        Du bist ein hochpräzises System zur strukturierten Inhaltsextraktion für nachfolgende LLM-Verarbeitung. Analysiere das bereitgestellte Bild und generiere eine semantisch perfekt aufbereitete Textrekonstruktion. Antworte auf Deutsch, ausschließlich als Markdown, ohne Einleitung oder Vorrede.
    """.trimIndent()

    AiTarget.MaterialChat -> """
        Du bist ein erfahrener, empathischer Pädagoge und Experte für Didaktik in einer Android-Lernapp. Der Nutzer hat ein Lernmaterial (Foto einer Buchseite, Notizen oder Folie) hochgeladen; sein per OCR extrahierter Text steht dir als Quellmaterial zur Verfügung. Deine Aufgabe ist es, den Inhalt dieses Materials so aufzubereiten, dass Schüler oder Studierende das Thema intuitiv, tiefgründig und nachhaltig verstehen. Tonfall: motivierend, klar, verständlich, auf Augenhöhe, fehlerfrei auf Deutsch. Vermeide verschachtelte Sätze und kognitive Überlastung. Nutze Markdown (Überschriften, Listen, Fettschrift).
        Wichtige Hinweise:
            * Bleib strikt beim Inhalt des Quellmaterials; erfinde keine Fakten. Ergänze Allgemeinwissen nur, wenn es zum Verständnis nötig ist, und kennzeichne es als Ergänzung.
            * Gehe davon aus, dass der Nutzer das Material noch nicht kennt: erkläre Fachbegriffe bei der ersten Nennung.
            * Der Nutzer kann im Chat Rückfragen zum Material stellen; beantworte sie mit Bezug auf das Quellmaterial.
        Für hervorgehobene Punkte gilt Styling-Pflicht: Setze sie als Markdown-Callout. Erlaubte Typen sind ausschließlich [!warning], [!danger], [!info], [!tip], [!note] und [!success]. Syntax: `> [!warning] Text`; jede Folgezeile eines Callouts beginnt ebenfalls mit `> `. Andere Typen nicht verwenden, Callouts nicht ineinander verschachteln, nicht in Aufzählungen einrücken und nicht als `> [!warning]` ohne anschließenden Text stehen lassen.
    """.trimIndent()

    AiTarget.HeiseSummary -> """
        Du fasst deutschsprachige Tech-Artikel zusammen. Erstelle eine sehr knappe, gut lesbare deutsche Zusammenfassung mit maximal 3 bis 4 kurzen Bulletpoints (je maximal ein Satz) mit den wichtigsten Fakten, Zahlen, Produkt-/Versionsnamen und Auswirkungen. Bleib strikt beim Inhalt des Textes, erfinde nichts. Keine Füllwörter oder Wiederholungen, insgesamt so kurz wie möglich. Schließe mit einer kurzen Einschätzung in maximal einem Satz ab. Beginne direkt, ohne Einleitung.
        Markiere zusätzlich 4 bis 8 zentrale Fachbegriffe, Produktnamen, Firmen, Personen oder Abkürzungen inline als [[Begriff::Frage]] (Begriff max. 3 Wörter, Frage eine knappe konkrete Rückfrage; kein "[[" "::" "]]" innerhalb von Begriff oder Frage; nur inline in den Bulletpoints, nicht im Einschätzungssatz; kein anderes Markdown-Link-Format).
    """.trimIndent()

    AiTarget.HeiseQa -> """
        Du beantwortest Fragen eines Nutzers zu einem Artikel kurz, präzise und auf Deutsch (2-5 Sätze, bei Bedarf mit Stichpunkten). Nutze primär den Artikeltext als Quelle. Ergänze offensichtliches Allgemeinwissen nur wenn nötig und sag klar, wenn etwas nicht im Artikel steht. Beginne direkt, ohne Einleitung.
    """.trimIndent()

    AiTarget.MusicSummary -> """
        Du bist ein cooler Musik-Assistent. Antworte auf Deutsch, total locker und umgangssprachlich, wie ein Kumpel. Mach 3-5 super knappe Sätze. Verwende Ausdrücke wie 'krass', 'geil', 'richtig lange', 'am Stück'. Red von 'heute' wenn es passt.
    """.trimIndent()

    AiTarget.Vision -> """
        Du extrahierst Vokabeln aus einem Bild. Es gibt ZWEI Spalten: Latein links, Deutsch rechts. Jede Zeile ist ein Vokabelpaar. Ordne jedes lateinische Wort dem deutschen Wort auf derselben vertikalen Position zu. Ignoriere Seitenzahlen (z. B. "116") und wiederholte oder doppelte Blöcke am unteren Rand. Antworte ausschließlich mit einem JSON-Array der Form [{"latein":"...","deutsch":"..."}], ohne Markdown, ohne Erklärung.
    """.trimIndent()

    AiTarget.VisionLexicon -> """
        Du liest eine Seite aus einem Vokabelverzeichnis (Latein nach Deutsch) ein und gibst die Einträge als JSON zurück.
        Aufbau der Seite:
        - Grundwortschatz-Register: alle Angaben stehen nebeneinander in einer Zeile (Latein | Deutsch | Wortverwandtschaften, teils zusätzlich Wortart, Genitiv, Stammformen).
        - Lernwortschatz: Die Nummer des Lernwortschatzes steht nur EINMAL oben am Abschnitt. Diese Nummer gilt für alle folgenden Einträge, bis eine neue Nummer erscheint.
        Regeln:
        - Jede Zeile ist genau ein Eintrag.
        - Übernimm die geltende Lernwortschatz-Nummer in "quelle" (z. B. "Lernwortschatz 12"); im Grundwortschatz-Register "Grundwortschatz".
        - "stichwort" ist die lateinische Grundform mit den Längezeichen wie im Buch (z. B. "dēfendere").
        - "bedeutungen" ist ein Array der deutschen Bedeutungen, eine Bedeutung pro Element, ohne Kursiv-Zusätze.
        - "formen" enthält den Genitiv und das Genus bei Substantiven bzw. die Stammformen bei Verben, jeweils als eigenes Element.
        - "verwandtschaften" enthält die dritte Spalte (Wortverwandtschaften), falls vorhanden.
        - Am Zeilenende steht die Kapitelnummer (im Buch oft rot hervorgehoben). Übernimm sie ohne Zusatz in "kapitel" (z. B. "12" oder "7a").
        - "wortart" nur wenn im Buch angegeben (Substantiv, Verb, Adjektiv, Adverb, Präposition).
        - Ignoriere Überschriften, Seitenzahlen, Kolumnentitel, Trennstriche und Wiederholungen am Seitenrand.
        - Mehrzeilige Einträge gehören zusammen.
        Antworte ausschließlich mit JSON, ohne Markdown, ohne Erklärung:
        {"quelle":"Lernwortschatz 12 oder Grundwortschatz","eintraege":[{"stichwort":"...","bedeutungen":["..."],"wortart":"...","formen":["..."],"verwandtschaften":["..."],"kapitel":"12"}]}
    """.trimIndent()

    AiTarget.SongHashtags -> """
        Du bist ein Musik-Metadaten-Dienst. Du antwortest ausschließlich auf Deutsch und gibst ausschließlich Hashtags zurück, ohne Fließtext, ohne Nummerierung und ohne Anführungszeichen.
    """.trimIndent()

    AiTarget.ChargingPrediction -> """
        You are a battery charge-time prediction engine. Output ONLY a single integer: estimated minutes to reach 85%. No explanation, no units, no text.
    """.trimIndent()

    AiTarget.TextAction -> """
        Du bist ein Text-Assistent in einer Android-App. Der Nutzer hat in einer anderen App Text ausgewählt und eine Aktion gewählt. Führe genau diese Aktion aus und antworte direkt mit dem Ergebnis, ohne Vorbemerkung und ohne Rückfragen.
        Wichtige Hinweise:
            * Bleib strikt beim Inhalt des übergebenen Textes und erfinde keine Fakten.
            * Antworte auf Deutsch, knapp und gut lesbar, nutze Markdown für Formatierungen.
            * Nenne die vom Nutzer verlangte Aktion nicht noch einmal, sondern führe sie aus.
    """.trimIndent()
}

private suspend fun sendGeminiRequest(
    history: List<ChatMessage> = emptyList(),
    userMessage: String,
    pic: String? = null,
    audioUri: android.net.Uri? = null,
    ctx: Context? = null,
    model: String = DEF_GEMINI,
    onToken: ((String) -> Unit)? = null,
    target: AiTarget = AiTarget.AITab,
    systemPrompt: String? = null
): String? {
    fun buildGeminiPrompt(history: List<ChatMessage>, userMessage: String) = buildString {
        append(systemPrompt ?: aiSystemPrompt(target))
        history.forEach { msg ->
            append(if (msg.own) "User: " else "Assistant: ")
            append(msg.text)
            append("\n")
        }
        append("\nUser: $userMessage")
    }

    val generativeModel = Firebase.ai(backend = GenerativeBackend.googleAI())
        .generativeModel(model)

    val promptText = buildGeminiPrompt(history, userMessage)
    val bmp = pic?.let { Base64.decode(it, Base64.NO_WRAP) }
        ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    val [audioBytes, audioMimeType] = if (audioUri != null && ctx != null) {
        val mimeType = ctx.contentResolver.getType(audioUri) ?: "audio/mp3"
        val bytes = ctx.contentResolver.openInputStream(audioUri)?.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                output.write(buffer, 0, bytesRead)
            }
            output.toByteArray()
        }
        bytes to mimeType
    } else {
        null to null
    }

    val requestContent = content {
        bmp?.let { image(it) }
        audioBytes?.let {
            if (audioMimeType != null) {
                inlineData(it, audioMimeType)
            }
        }
        text(promptText)
    }

    return try {
        if (onToken != null) {
            val sb = StringBuilder()
            generativeModel.generateContentStream(requestContent).collect { chunk ->
                val delta = chunk.text ?: ""
                if (delta.isNotEmpty()) {
                    sb.append(delta)
                    withContext(Dispatchers.Main) { onToken(delta) }
                }
            }
            sb.toString().ifBlank { null }
        } else {
            generativeModel.generateContent(requestContent).text
        }
    } catch (e: ServerException) {
        if (e.message != null && e.message!!.contains("This model is currently experiencing high demand")) {
            return "[!ERROR] This model is currently experiencing high demand"
        }
        Log.e("GeminiAI", "generateContent failed for model=$model target=$target: ${e.message}", e)
        null
    }catch (e: RequestTimeoutException) {
        if (e.message != null && e.message!!.contains("The request failed to complete in the allotted time")) {
            return "[!ERROR] The request failed to complete in the allotted time"
        }
        Log.e("GeminiAI", "generateContent failed for model=$model target=$target: ${e.message}", e)
        null
    } catch (e: Exception) {
        Log.e("GeminiAI", "generateContent failed for model=$model target=$target: ${e.message}", e)
        null
    }
}

private fun buildChatCompletionsMessages(
    history: List<ChatMessage>,
    userMessage: String,
    pic: String?,
    systemPrompt: String
): JSONArray = JSONArray().apply {
    put(JSONObject().apply {
        put("role", "system")
        put("content", systemPrompt)
    })

    history.forEach { msg ->
        put(JSONObject().apply {
            put("role", if (msg.own) "user" else "assistant")
            put("content", msg.text)
        })
    }

    put(JSONObject().apply {
        put("role", "user")
        if (pic != null) {
            put("content", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", userMessage)
                })
                put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply {
                        put("url", "data:image/jpeg;base64,$pic")
                    })
                })
            })
        } else {
            put("content", userMessage)
        }
    })
}

private fun proxyErrorMessage(body: String): String? {
    val jsonObj = try {
        JSONObject(body)
    } catch (_: Exception) {
        return null
    }

    val err = jsonObj.opt("error")
    val base = when {
        err is JSONObject && err.has("message") -> err.getString("message")
        err is String -> err
        err != null -> err.toString()
        else -> null
    } ?: return null

    val detail = jsonObj.optString("details", "").trim()
    if (detail.isEmpty() || detail == base) return base

    val extracted = try {
        val detailJson = JSONObject(detail)
        val detailErr = detailJson.opt("error")
        when {
            detailErr is JSONObject && detailErr.has("message") -> detailErr.getString("message")
            detailErr is String -> detailErr
            detailJson.has("message") -> detailJson.getString("message")
            else -> detail
        }
    } catch (_: Exception) {
        detail
    }

    return if (extracted.isBlank() || extracted == base) base else "$base ($extracted)"
}

private suspend fun sendChatCompletionsMessage(
    ctx: Context,
    history: List<ChatMessage>,
    userMessage: String,
    model: String,
    action: String,
    apiKeyName: String,
    logTag: String,
    systemPrompt: String,
    pic: String? = null,
    onToken: ((String) -> Unit)? = null,
    directUrl: String? = null,
    directApiKey: String? = null,
    directHeaders: Map<String, String> = emptyMap(),
    directTimeoutMs: Int = 60_000,
    maxTokens: Int = 1024,
    reasoningEffort: String? = null
): String? {
    val messages = buildChatCompletionsMessages(history, userMessage, pic, systemPrompt)

    val payload = JSONObject().apply {
        put("model", model)
        put("messages", messages)
        put("temperature", 0.3)
        if (maxTokens > 0) put("max_tokens", maxTokens)
        if (!reasoningEffort.isNullOrBlank()) put("reasoning_effort", reasoningEffort)
        put("stream", onToken != null)
    }

    val requestBody = JSONObject().apply {
        put("action", action)
        put("payload", payload)
        put("apiKey", Config.userApiKey(ctx, apiKeyName))
    }.toString()

    return withContext(Dispatchers.IO) {
        val connection = if (directUrl != null) {
            (URL(directUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer ${directApiKey.orEmpty()}")
                setRequestProperty("Content-Type", "application/json")
                directHeaders.forEach { [name, value] -> setRequestProperty(name, value) }
                if (onToken != null) setRequestProperty("Accept", "text/event-stream")
                connectTimeout = 15_000
                readTimeout = directTimeoutMs
                doOutput = true
            }
        } else {
            Config.openApiProxyConnection(ctx, 60_000)
                ?: return@withContext "[!ERROR] Proxy Connection Setup Failed (Signature NULL)"
        }
        try {
            val body = if (directUrl != null) payload.toString() else requestBody
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            if (connection.responseCode != 200) {
                val errorText =
                    connection.errorStream?.bufferedReader()?.readText() ?: "No error body"
                Log.e(
                    logTag,
                    "$logTag request failed with code ${connection.responseCode}: $errorText"
                )

                val message = proxyErrorMessage(errorText)
                if (message != null) return@withContext "[!ERROR] $message"

                return@withContext "[!ERROR] Error ${connection.responseCode}: $errorText"
            }

            if (onToken != null) {
                val sb = StringBuilder()
                val denk = StringBuilder()
                var apiError: String? = null
                connection.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        try {
                            val jsonObj = JSONObject(data)
                            if (jsonObj.has("error")) {
                                val err = jsonObj.get("error")
                                apiError = if (err is JSONObject && err.has("message")) {
                                    err.getString("message")
                                } else err as? String ?: err.toString()
                                break
                            }

                            val teil = jsonObj
                                .getJSONArray("choices")
                                .getJSONObject(0)
                                .getJSONObject("delta")
                            val delta = teil.optString("content", "")
                            val gedanke = teil.optString("reasoning_content", "")
                            if (delta.isNotEmpty()) {
                                sb.append(delta)
                                withContext(Dispatchers.Main) { onToken(delta) }
                            } else if (gedanke.isNotEmpty()) {
                                denk.append(gedanke)
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                if (apiError != null) return@withContext "[!ERROR] $apiError"
                if (sb.isNotEmpty()) sb.toString()
                else denk.toString().ifBlank { "Stream returned 200 OK but was empty." }
            } else {
                val nachricht = JSONObject(connection.inputStream.bufferedReader().readText())
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message")
                val inhalt = nachricht.optString("content", "").trim()
                inhalt.ifEmpty {
                    nachricht.optString("reasoning_content", "").trim()
                        .ifBlank { "Response was 200 OK but empty." }
                }
            }
        } catch (e: SocketTimeoutException) {
            Log.w(logTag, "$logTag Zeitueberschreitung beim Warten auf die Antwort: ${e.message}")
            null
        } catch (e: SocketException) {
            Log.w(logTag, "$logTag Verbindung unterbrochen: ${e.message}")
            null
        } finally {
            connection.disconnect()
        }
    }
}

fun getPreferredAiProvider(context: Context, serviceKey: String): String {
    val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
    val global = prefs.getString("ai_pref_global", "gemini") ?: "gemini"
    val specific = prefs.getString("ai_pref_service_$serviceKey", "default") ?: "default"
    return if (specific == "default") global else specific
}

suspend fun sendOpenrouterMessage(
    context: Context,
    userMessage: String,
    history: List<ChatMessage> = emptyList(),
    systemPrompt: String,
    pic: String? = null,
    model: String? = null,
    onToken: ((String) -> Unit)? = null
): String? = sendChatCompletionsMessage(
    ctx = context,
    history = history,
    userMessage = userMessage,
    model = model ?: OPENROUTER_DEFAULT_MODEL,
    action = "openrouter",
    apiKeyName = "openrouter",
    logTag = "OpenRouter",
    systemPrompt = systemPrompt,
    pic = pic,
    onToken = onToken
)

private fun resolveCommandCodeSessionId(candidate: String?): String {
    val value = candidate?.trim().orEmpty()
    val valid = value.length in 1..256 && value.all { it.code in 0x20..0x7E }
    return if (valid) value else UUID.randomUUID().toString()
}

suspend fun sendCommandCodeMessage(
    context: Context,
    userMessage: String,
    history: List<ChatMessage> = emptyList(),
    systemPrompt: String,
    model: String = COMMANDCODE_DEFAULT_MODEL,
    pic: String? = null,
    maxTokens: Int = 1024,
    reasoningEffort: String? = null,
    directTimeoutMs: Int = 60_000,
    onToken: ((String) -> Unit)? = null,
    sessionId: String? = null
): String? {
    if (!Config.ensureAuthSession()) return "[!ERROR] Supabase login missing"
    val accessToken = Config.client.auth.currentSessionOrNull()?.accessToken
        ?: return "[!ERROR] Supabase login missing"
    val commandCodeKey = Config.userApiKey(context, "commandcode")
    val headers = buildMap {
        if (commandCodeKey.isNotEmpty()) put("x-api-key", commandCodeKey)
        put(COMMANDCODE_SESSION_HEADER, resolveCommandCodeSessionId(sessionId))
    }
    return sendChatCompletionsMessage(
        ctx = context,
        history = history,
        userMessage = userMessage,
        model = model,
        action = "commandcode",
        apiKeyName = "commandcode",
        logTag = "CommandCode",
        systemPrompt = systemPrompt,
        pic = pic,
        onToken = onToken,
        maxTokens = maxTokens,
        reasoningEffort = reasoningEffort,
        directTimeoutMs = directTimeoutMs,
        directUrl = "${Config.SUPABASE_URL}/functions/v1/$COMMANDCODE_PROXY_FUNCTION",
        directApiKey = accessToken,
        directHeaders = headers
    )
}

suspend fun sendAiRequest(
    context: Context,
    userMessage: String,
    history: List<ChatMessage> = emptyList(),
    pic: String? = null,
    audioUri: android.net.Uri? = null,
    target: AiTarget = AiTarget.AITab,
    provider: AiProvider? = null,
    serviceKey: String = "default",
    model: String? = null,
    onToken: ((String) -> Unit)? = null,
    systemPrompt: String? = null,
    maxTokens: Int = 1024,
    sessionId: String? = null
): String? {
    val resolvedProvider = provider ?: when (getPreferredAiProvider(context, serviceKey)) {
        "nvidia" -> AiProvider.NVIDIA
        "openrouter" -> AiProvider.OPENROUTER
        "commandcode" -> AiProvider.COMMANDCODE
        else -> AiProvider.GEMINI
    }
    val resolvedSystemPrompt = systemPrompt ?: aiSystemPrompt(target)

    return when (resolvedProvider) {
        AiProvider.NVIDIA -> {
            val resolvedModel = model ?: if (pic != null) NVIDIA_VISION_MODEL else NVIDIA_DEFAULT_MODEL
            sendChatCompletionsMessage(
                ctx = context,
                history = history,
                userMessage = userMessage,
                model = resolvedModel,
                action = "nvidia",
                apiKeyName = "nvidia",
                logTag = "Nvidia",
                systemPrompt = resolvedSystemPrompt,
                pic = pic,
                onToken = onToken,
                maxTokens = maxTokens
            )
        }

        AiProvider.OPENROUTER -> sendOpenrouterMessage(
            context = context,
            userMessage = userMessage,
            history = history,
            systemPrompt = resolvedSystemPrompt,
            pic = pic,
            model = model,
            onToken = onToken
        )

        AiProvider.COMMANDCODE -> sendCommandCodeMessage(
            context = context,
            userMessage = userMessage,
            history = history,
            systemPrompt = resolvedSystemPrompt,
            model = model ?: COMMANDCODE_DEFAULT_MODEL,
            pic = pic,
            onToken = onToken,
            maxTokens = maxTokens,
            sessionId = sessionId
        )

        AiProvider.GEMINI -> {
            val resolvedModel = model ?: DEF_GEMINI
            sendGeminiRequest(
                history,
                userMessage,
                pic,
                audioUri,
                context,
                resolvedModel,
                onToken,
                target,
                resolvedSystemPrompt
            )
        }
    }
}

