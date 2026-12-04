package com.ouroboros.ring.journal

import android.content.Context
import com.ouroboros.ring.db.FoodLogEntity
import com.ouroboros.ring.db.LabResultEntity
import com.ouroboros.ring.db.WellbeingLogEntity
import com.ouroboros.ring.readout.GemmaInference
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Deterministic regex-based extractor for voice-journal transcripts.
 *
 * v1 deliberately avoids the LLM path -- regex is bulletproof for the
 * obvious cases (lab values with units, weight, mood keywords) and a
 * 1B-model JSON-extraction attempt would be unreliable. Once the 4B
 * model is on disk (Slice 4d / [com.ouroboros.ring.readout.GemmaInference]
 * .isExtractionCapable), an LLM pass can be added that only fires for
 * transcripts the regex pass left empty.
 *
 * Every extraction also stashes the raw transcript in the source journal
 * row regardless -- nothing the user said is ever discarded.
 */
data class Extracted(
    val foods: List<FoodLogEntity> = emptyList(),
    val labs: List<LabResultEntity> = emptyList(),
    val wellbeing: WellbeingLogEntity? = null,
    val baseline: BaselineUpdates = BaselineUpdates(),
    val parserNotes: String,
) {
    val isEmpty: Boolean
        get() = foods.isEmpty() && labs.isEmpty() && wellbeing == null && baseline.isEmpty
}

data class BaselineUpdates(
    val age: Int? = null,
    val sex: String? = null,
    val heightCm: Int? = null,
    val weightKg: Float? = null,
) {
    val isEmpty: Boolean
        get() = age == null && sex == null && heightCm == null && weightKg == null
}

object JournalParser {

    private val WEIGHT = Regex(
        """(?:(?:i\s+(?:weigh|am)|weight\s+(?:is\s+)?))(\d{2,3}(?:\.\d+)?)\s*(kg|kgs|kilos|kilograms|lb|lbs|pounds)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val WEIGHT_BARE = Regex(
        """\b(\d{2,3}(?:\.\d+)?)\s*(kg|kilograms|lb|lbs|pounds)\b""",
        RegexOption.IGNORE_CASE,
    )
    // Bare "185 cm" anywhere in the transcript counts -- the unit anchor is
    // unambiguous (no other body measurement uses cm). Avoids the prior bug
    // where "I am 54 185 cm" couldn't match: the AGE regex consumed "I am 54"
    // and left "185 cm" without the required "I am" prefix for height.
    private val HEIGHT_CM = Regex(
        """\b(\d{2,3})\s*(?:cm|centimeters|centimetres)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val HEIGHT_FT = Regex(
        """(?:height\s+(?:is\s+)?|i\s+am\s+)?(\d)\s*(?:feet|foot|ft)\s*(\d{1,2})?\s*(?:inches|inch|in)?""",
        RegexOption.IGNORE_CASE,
    )
    private val AGE = Regex(
        """(?:i\s+am|aged?)\s+(\d{1,3})\s*(?:years?\s*old|yo)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LABS = Regex(
        """\b(ldl|hdl|cholesterol|triglycerides|glucose|fasting\s+glucose|hba1c|a1c|tsh|t3|t4|crp|ferritin|hemoglobin|hgb|vitamin\s+d|b12)\s+(?:is|was|of|at|equals?)?\s*(\d+(?:\.\d+)?)\s*([a-z%/]+(?:/[a-z]+)?)?""",
        RegexOption.IGNORE_CASE,
    )
    private val BP = Regex(
        """\b(?:blood\s+pressure|bp)\s+(?:is|was|of|at)?\s*(\d{2,3})\s*(?:over|/|on|by)\s*(\d{2,3})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MEAL = Regex(
        """\b(breakfast|lunch|dinner|snack)\s+(?:was|i\s+had|consisted\s+of)\s+([^.,;!?]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val ATE = Regex(
        """\b(?:i\s+ate|i\s+had|i'?ve\s+eaten|just\s+ate)\s+([^.,;!?]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val MOOD_KEYWORDS = mapOf(
        "great" to listOf("amazing", "fantastic", "wonderful", "excellent", "energized", "feeling great"),
        "good" to listOf("feeling good", "feeling fine", "okay", "alright", "decent", "feeling well"),
        "low" to listOf("tired", "drained", "exhausted", "fatigued", "low energy", "sluggish"),
        "stressed" to listOf("stressed", "anxious", "overwhelmed", "tense", "nervous"),
        "bad" to listOf("sick", "unwell", "feeling bad", "terrible", "feeling awful", "ill"),
    )

    fun extract(
        transcript: String,
        now: Long = System.currentTimeMillis(),
    ): Extracted {
        if (transcript.isBlank()) return Extracted(parserNotes = "empty transcript")
        val notes = mutableListOf<String>()

        val labs = mutableListOf<LabResultEntity>()
        LABS.findAll(transcript).forEach { m ->
            val name = m.groupValues[1].lowercase().replace(Regex("\\s+"), "_")
            val value = m.groupValues[2].toFloatOrNull() ?: return@forEach
            val unit = m.groupValues[3].ifBlank { defaultUnitFor(name) }
            labs += LabResultEntity(
                test_name = canonicalLabName(name),
                collected_at = now,
                source_journal_at = now,
                value = value,
                unit = unit,
            )
        }
        BP.findAll(transcript).forEach { m ->
            val sys = m.groupValues[1].toFloatOrNull() ?: return@forEach
            val dia = m.groupValues[2].toFloatOrNull() ?: return@forEach
            labs += LabResultEntity("bp_systolic", now, now, sys, "mmHg")
            labs += LabResultEntity("bp_diastolic", now, now + 1, dia, "mmHg")
        }
        if (labs.isNotEmpty()) notes += "labs:${labs.size}"

        val baseline = extractBaseline(transcript)
        if (!baseline.isEmpty) notes += "baseline"

        val foods = mutableListOf<FoodLogEntity>()
        var foodIdx = 0L
        MEAL.findAll(transcript).forEach { m ->
            val mealType = m.groupValues[1].lowercase()
            val items = m.groupValues[2].trim()
            if (items.isNotBlank()) {
                foods += FoodLogEntity(now + foodIdx, now, mealType, items)
                foodIdx += 1
            }
        }
        if (foods.isEmpty()) {
            ATE.findAll(transcript).forEach { m ->
                val items = m.groupValues[1].trim()
                if (items.isNotBlank()) {
                    foods += FoodLogEntity(now + foodIdx, now, null, items)
                    foodIdx += 1
                }
            }
        }
        if (foods.isNotEmpty()) notes += "food:${foods.size}"

        val mood = MOOD_KEYWORDS.entries
            .firstOrNull { (_, kws) -> kws.any { kw -> transcript.contains(kw, ignoreCase = true) } }
            ?.key
        val wellbeing = mood?.let {
            notes += "mood:$it"
            WellbeingLogEntity(
                logged_at = now,
                source_journal_at = now,
                mood = it,
                notes = transcript.take(200),
            )
        }

        val parserNotes = if (notes.isEmpty()) "no structured fields detected"
            else notes.joinToString(", ")
        return Extracted(foods, labs, wellbeing, baseline, parserNotes)
    }

    private fun extractBaseline(t: String): BaselineUpdates {
        val age = AGE.find(t)?.groupValues?.get(1)?.toIntOrNull()
        val weightKg = (WEIGHT.find(t) ?: WEIGHT_BARE.find(t))?.let { m ->
            val v = m.groupValues[1].toFloatOrNull() ?: return@let null
            val unit = m.groupValues[2].lowercase()
            if (unit.startsWith("lb") || unit == "pounds") v * 0.45359f else v
        }
        val heightCm = HEIGHT_CM.find(t)?.groupValues?.get(1)?.toIntOrNull()
            ?: HEIGHT_FT.find(t)?.let { m ->
                val ft = m.groupValues[1].toIntOrNull() ?: return@let null
                val inch = m.groupValues[2].toIntOrNull() ?: 0
                ((ft * 12 + inch) * 2.54f).toInt()
            }
        val sex = when {
            Regex("""\b(male|man|guy)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "male"
            Regex("""\b(female|woman)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t) -> "female"
            else -> null
        }
        return BaselineUpdates(age, sex, heightCm, weightKg)
    }

    private fun canonicalLabName(raw: String): String = when (raw) {
        "a1c" -> "hba1c"
        "fasting_glucose" -> "glucose"
        "hgb" -> "hemoglobin"
        else -> raw
    }

    private fun defaultUnitFor(name: String): String = when (name) {
        "ldl", "hdl", "cholesterol", "triglycerides", "glucose" -> "mg/dL"
        "hba1c", "a1c" -> "%"
        "tsh" -> "mIU/L"
        "ferritin", "vitamin_d" -> "ng/mL"
        "b12" -> "pg/mL"
        "hemoglobin", "hgb" -> "g/dL"
        else -> ""
    }

    // -------- LLM extraction (Gemma 4 E4B path) --------

    @Serializable
    private data class LlmExtraction(
        val age: Int? = null,
        val sex: String? = null,
        val height_cm: Int? = null,
        val weight_kg: Float? = null,
        val conditions: String? = null,
        val medications: String? = null,
        val lifestyle_notes: String? = null,
        val goals: String? = null,
    )

    private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Run a JSON-extraction pass on [transcript] using Gemma 4 E4B. The
     * prompt instructs the model to infer reasonable units when bare
     * numbers are spoken in a personal-intro context (so "54 Male 6 200"
     * is read as age=54, sex=male, height=6ft, weight=200lb).
     *
     * Falls back to the regex extractor if the model isn't on disk, the
     * call fails, or the response can't be parsed as JSON.
     */
    suspend fun extractWithLlm(
        transcript: String,
        context: Context,
        now: Long = System.currentTimeMillis(),
    ): Extracted {
        if (transcript.isBlank()) return Extracted(parserNotes = "empty transcript")
        if (!GemmaInference.isExtractionCapable(context)) return extract(transcript, now)

        val response = runCatching {
            GemmaInference.get(context).generate(buildLlmPrompt(transcript))
        }.getOrElse { return extract(transcript, now) }

        val json = extractFirstJson(response) ?: return extract(transcript, now)
        val parsed = runCatching { lenientJson.decodeFromString<LlmExtraction>(json) }
            .getOrElse { return extract(transcript, now) }

        // Normalize sex to controlled vocabulary.
        val sex = parsed.sex?.lowercase()?.let {
            when {
                it.startsWith("m") -> "male"
                it.startsWith("f") -> "female"
                else -> null
            }
        }

        return Extracted(
            baseline = BaselineUpdates(
                age = parsed.age,
                sex = sex,
                heightCm = parsed.height_cm,
                weightKg = parsed.weight_kg,
            ),
            parserNotes = "llm-extracted",
        )
    }

    private fun buildLlmPrompt(transcript: String): String = buildString {
        appendLine("You extract structured personal data from a short voice transcript.")
        appendLine("Output ONLY a JSON object. No prose before or after. Omit any field you can't confidently infer.")
        appendLine()
        appendLine("Schema:")
        appendLine("{ \"age\": int|null, \"sex\": \"male\"|\"female\"|null, \"height_cm\": int|null, \"weight_kg\": float|null, \"conditions\": string|null, \"medications\": string|null, \"lifestyle_notes\": string|null, \"goals\": string|null }")
        appendLine()
        appendLine("Unit inference rules (apply when units are missing in a personal-intro context):")
        appendLine("- A bare 5 or 6 likely means feet (height). Convert to cm: feet*30.48.")
        appendLine("- A bare 100..400 likely means pounds (weight). Convert to kg: pounds*0.4536.")
        appendLine("- A bare 18..120 likely means age in years.")
        appendLine()
        appendLine("EXAMPLE input: \"54 Male 6 200\"")
        appendLine("EXAMPLE output: {\"age\":54,\"sex\":\"male\",\"height_cm\":183,\"weight_kg\":90.7}")
        appendLine()
        appendLine("EXAMPLE input: \"I'm 32 years old, female, around 5 foot 8 and 130 pounds. I take a beta blocker for hypertension.\"")
        appendLine("EXAMPLE output: {\"age\":32,\"sex\":\"female\",\"height_cm\":173,\"weight_kg\":59.0,\"conditions\":\"hypertension\",\"medications\":\"beta blocker\"}")
        appendLine()
        append("INPUT: \"")
        append(transcript)
        appendLine("\"")
        append("OUTPUT:")
    }

    /** Extract the first balanced {...} block from [text]. Also used by train/SetParser. */
    internal fun extractFirstJson(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        for (i in start until text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return text.substring(start, i + 1) }
            }
        }
        return null
    }
}
