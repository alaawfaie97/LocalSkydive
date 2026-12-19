package com.localskydive.agent.memory

import android.content.Context
import com.localskydive.agent.tools.AndroidToolBox
import java.io.File
import java.util.Locale

/**
 * Standard SKILL.md import/export codec compatible with anthropics/skills, OpenMinis, and nanoMuse
 * while preserving LocalSkydive's Instant/Playbook steps and evolution metrics.
 */
object SkillMarkdownCodec {

    fun slugify(name: String): String {
        val cleaned = name.lowercase()
            .replace(Regex("""[^\p{L}\p{N}\-_ ]+"""), " ")
            .trim()
            .replace(Regex("""\s+"""), "-")
        return cleaned.ifBlank { "skill-${System.currentTimeMillis()}" }.take(48)
    }

    fun toSkillMarkdown(skill: LearnedSkill): String {
        val sb = StringBuilder()
        val nameSlug = slugify(skill.originalPhrase.ifBlank { skill.normalizedPhrase })
        val desc = (skill.playbookHint.ifBlank { skill.originalPhrase })
            .replace("\n", " ")
            .replace("\"", "'")
            .take(180)
        val rateStr = String.format(Locale.US, "%.2f", skill.successRate)

        sb.appendLine("---")
        sb.appendLine("name: \"$nameSlug\"")
        sb.appendLine("description: \"$desc\"")
        sb.appendLine("kind: \"${skill.kind}\"")
        sb.appendLine("normalized_phrase: \"${skill.normalizedPhrase.replace("\"", "'")}\"")
        if (skill.appPackage.isNotBlank()) sb.appendLine("app_package: \"${skill.appPackage}\"")
        if (skill.taskType.isNotBlank()) sb.appendLine("task_type: \"${skill.taskType}\"")
        sb.appendLine("success_rate: $rateStr")
        sb.appendLine("revision: ${skill.revision}")
        sb.appendLine("uses: ${skill.usesCount}")
        sb.appendLine("---")
        sb.appendLine()
        sb.appendLine("# ${skill.originalPhrase.ifBlank { skill.normalizedPhrase }}")
        sb.appendLine()
        val resolvedTaskType = skill.taskType.ifBlank { SkillMemoryStore.detectTaskType(skill.originalPhrase) }
        val instructions = SkillMemoryStore.withPlaybookNotes(skill.playbookHint, resolvedTaskType)
        if (instructions.isNotBlank()) {
            sb.appendLine("## Instructions")
            sb.appendLine(instructions)
            sb.appendLine()
        }
        if (skill.steps.isNotEmpty()) {
            sb.appendLine("## Steps")
            skill.steps.forEachIndexed { idx, step ->
                val p1 = step.param1.replace("`", "'")
                val p2 = step.param2.replace("`", "'")
                sb.appendLine("${idx + 1}. `${step.action}` | `$p1` | `$p2`")
            }
        }
        return sb.toString().trimEnd() + "\n"
    }

    /**
     * Parses a SKILL.md document into a LearnedSkill.
     * Supports both full LocalSkydive SKILL.md (with `## Steps`) and external anthropics/skills
     * SKILL.md files containing only YAML frontmatter (`name` + `description`) and markdown instructions.
     */
    fun parseSkillMarkdown(markdown: String, fallbackName: String = ""): LearnedSkill? {
        val raw = markdown.trim()
        if (raw.isBlank()) return null

        val meta = mutableMapOf<String, String>()
        var body = raw

        if (raw.startsWith("---")) {
            val endIdx = raw.indexOf("\n---", startIndex = 3)
            if (endIdx > 3) {
                val fmBlock = raw.substring(3, endIdx).trim()
                body = raw.substring(endIdx + 4).trim()
                for (line in fmBlock.lines()) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                        .removeSurrounding("\"")
                        .removeSurrounding("'")
                        .trim()
                    if (key.isNotBlank()) meta[key] = value
                }
            }
        }

        val steps = mutableListOf<LearnedStep>()
        val instructionLines = mutableListOf<String>()
        var inStepsSection = false

        for (line in body.lines()) {
            val t = line.trim()
            if (t.startsWith("## ") && t.substring(3).trim().equals("steps", ignoreCase = true)) {
                inStepsSection = true
                continue
            }
            if (t.startsWith("## ") && inStepsSection) {
                inStepsSection = false
                continue
            }
            if (inStepsSection && t.isNotBlank()) {
                val parsed = parseStepLine(t)
                if (parsed != null) steps.add(parsed)
            } else if (!t.startsWith("# ") && !t.startsWith("## ") && t.isNotBlank()) {
                instructionLines.add(t)
            }
        }

        val headingTitle = body.lines()
            .firstOrNull { it.trim().startsWith("# ") }
            ?.trim()
            ?.removePrefix("# ")
            ?.trim()
            .orEmpty()

        val origPhrase = headingTitle
            .ifBlank { meta["name"].orEmpty() }
            .ifBlank { fallbackName }
            .trim()
        val normPhrase = meta["normalized_phrase"]
            ?.takeIf { it.isNotBlank() }
            ?: SkillMemoryStore.normalize(origPhrase)

        if (normPhrase.length < 2) return null

        val kind = meta["kind"]?.lowercase()?.takeIf {
            it == LearnedSkill.KIND_INSTANT || it == LearnedSkill.KIND_PLAYBOOK
        } ?: LearnedSkill.KIND_PLAYBOOK

        val desc = meta["description"].orEmpty()
        val bodyInstructions = instructionLines.joinToString(" ").trim()
        val parsedTaskType = meta["task_type"].orEmpty().ifBlank { SkillMemoryStore.detectTaskType(origPhrase) }
        val hint = when {
            steps.isNotEmpty() -> SkillMemoryStore.withPlaybookNotes(
                SkillMemoryStore.buildPlaybookHint(steps),
                parsedTaskType
            )
            desc.isNotBlank() && bodyInstructions.isNotBlank() && !bodyInstructions.equals(desc, true) ->
                "$desc — $bodyInstructions".take(600)
            bodyInstructions.isNotBlank() -> bodyInstructions.take(600)
            desc.isNotBlank() -> desc.take(600)
            else -> origPhrase
        }

        return LearnedSkill(
            normalizedPhrase = normPhrase,
            originalPhrase = origPhrase.ifBlank { normPhrase },
            kind = kind,
            steps = steps,
            playbookHint = hint,
            usesCount = meta["uses"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
            taskType = parsedTaskType,
            appPackage = meta["app_package"].orEmpty().ifBlank { SkillMemoryStore.detectAppHint(origPhrase) },
            generalizedPhrase = SkillMemoryStore.generalizeCommand(origPhrase),
            successCount = 1,
            failureCount = 0,
            lastUsedAt = System.currentTimeMillis(),
            lastResultNote = "مستورد من SKILL.md",
            disabled = false,
            revision = meta["revision"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
            source = "skill_md"
        )
    }

    private fun parseStepLine(line: String): LearnedStep? {
        val stripped = line
            .replace(Regex("""^\d+\.\s*"""), "")
            .replace(Regex("""^[-*]\s*"""), "")
            .trim()
        if (!stripped.contains('|') && !stripped.startsWith("`")) return null
        val parts = stripped.split('|').map { col ->
            col.trim().removeSurrounding("`").trim()
        }
        val action = parts.getOrNull(0).orEmpty().trim()
        if (action.isBlank()) return null
        return LearnedStep(
            action = action,
            param1 = parts.getOrNull(1).orEmpty(),
            param2 = parts.getOrNull(2).orEmpty()
        )
    }

    fun exportAllToDownloads(context: Context, toolBox: AndroidToolBox): Pair<Int, String> {
        val skills = SkillMemoryStore.loadAll(context)
        if (skills.isEmpty()) return 0 to "لا توجد مهارات لتصديرها."

        val skillsRoot = File(context.filesDir, "skills")
        if (!skillsRoot.exists()) skillsRoot.mkdirs()

        val indexSb = StringBuilder()
        indexSb.appendLine("# LocalSkydive Skills Index (${skills.size})")
        indexSb.appendLine()

        var exported = 0
        for (skill in skills) {
            val slug = slugify(skill.originalPhrase.ifBlank { skill.normalizedPhrase })
            val md = toSkillMarkdown(skill)

            val localSkillDir = File(skillsRoot, slug)
            if (!localSkillDir.exists()) localSkillDir.mkdirs()
            File(localSkillDir, "SKILL.md").writeText(md)

            val filename = "skill_$slug.md"
            val res = toolBox.writeRawDocument(filename, md)
            if (res.ok) exported++

            val ratePct = (skill.successRate * 100).toInt()
            indexSb.appendLine("- **${skill.originalPhrase}** (`${skill.kind}` · $ratePct% · rev ${skill.revision}) -> `$filename`")
        }
        toolBox.writeRawDocument("SKILLS_INDEX.md", indexSb.toString())
        return exported to "Downloads/LocalSkydive/ (SKILLS_INDEX.md + $exported مهارات)"
    }
}
