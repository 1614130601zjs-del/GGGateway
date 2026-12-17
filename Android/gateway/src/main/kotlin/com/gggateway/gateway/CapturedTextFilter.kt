package com.gggateway.gateway

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * “复制正文”清洗项，跟设置页里的开关一一对应（对齐 ovo 的过滤勾选）。
 * 展开分段 JSON 和拆分幕（<act_curtain>）不受这里控制，在 [cleanCapturedText] 里始终处理——
 * 这两项是格式还原，不是"要不要过滤"的选择。
 */
data class CaptureTextFilterOptions(
    /** 去掉 <thinking>/<blend>/<electric>/<rainchain>/<story-record>/<xxs_postscript> 等思维链/结构标签。 */
    val stripThinking: Boolean = true,
    /** 去掉 <imgthink> 生图思维链块。 */
    val stripImgthink: Boolean = true,
    /** 去掉 HTML 注释（含断线留下的未闭合半截）。 */
    val stripComments: Boolean = true,
    /** 去掉独占一行的 title###...###/image###...### 装饰标签。 */
    val stripImgTags: Boolean = false,
    /** 把挤成一团没有换行的正文按标签结构重新分行。 */
    val reflow: Boolean = true,
) {
    companion object {
        fun from(config: GatewayConfig) = CaptureTextFilterOptions(
            stripThinking = config.captureTextStripThinking,
            stripImgthink = config.captureTextStripImgthink,
            stripComments = config.captureTextStripComments,
            stripImgTags = config.captureTextStripImgTags,
            reflow = config.captureTextReflow,
        )
    }
}

/**
 * 把 decodeCapturedText() 拿到的"模型原话"再套一遍跟 OVO 缓存助手（ovo-parser / OVO Cache
 * Companion 1.0.20）同款的清洗：展开分段 JSON（seg_1/seg_2/...+tw_postscript，只取各段正文）、
 * 拆掉 OVO 的分幕外壳（<act_curtain>，保留幕内正文、丢掉标签本身，这两项始终处理），再按
 * [options] 决定要不要去思维链类标签、<imgthink> 块、HTML 注释、title###/image### 装饰标签、
 * 要不要把挤成一团没有换行的正文重新分行。不处理用户自定义标签（GG 这边暂时没有对应设置
 * 界面）。解析中任何一步出错都直接回退到清洗前的文本，绝不让"复制正文"因为格式解析失败而
 * 拿不到东西。
 */
fun cleanCapturedText(text: String, options: CaptureTextFilterOptions = CaptureTextFilterOptions()): String {
    if (text.isBlank()) return text
    return runCatching {
        // 顺序跟 ovo-parser 的 parse() 对齐：先展开分段 JSON、拆分幕，再趁标签还在时把挤成一团
        // 的正文按结构重新分行（这样 ActionChoices/eggroom/UpdateVariable 这些不会被默认过滤掉
        // 的标签也能正常分行），最后才去掉思维链一类会被整段丢弃的标签。
        var t = unwrapSegmentJson(text) ?: text
        t = stripActCurtainTags(t)
        if (options.reflow) t = restoreBreaks(t)
        t = normalizeContentParagraphSpacing(t)
        t = applyTagFilter(t, options)
        t = normalizeContentParagraphSpacing(t)
        t
    }.getOrDefault(text)
}

private val segKeyRegex = Regex("^seg_?\\d+$", RegexOption.IGNORE_CASE)
private val segFencedRegex = Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE)
private val segTrailingFenceRegex = Regex("\\s*```\\s*$")
private val segHasKeyRegex = Regex("\"seg_?\\d+\"\\s*:", RegexOption.IGNORE_CASE)
private val segPartialRegex = Regex("\"seg_?(\\d+)\"\\s*:\\s*\\{[\\s\\S]*?\"text\"\\s*:\\s*((?:[^\"\\\\]|\\\\.)*)(\"?)", RegexOption.IGNORE_CASE)

// 正文被模型包成分段 JSON：{"seg_1":{"beat":"..","text":".."}, ..., "tw_postscript":".."}
// 只取各段 text，按段号拼接；beat 和 tw_postscript 丢弃。整段解析不出来时，退回逐段正则抠取
// （兼容断线导致最后一段没有收尾引号的情况）。
private fun unwrapSegmentJson(text: String): String? {
    var s = text.trim()
    if (s.isEmpty()) return null
    s = s.replace(segFencedRegex, "").replace(segTrailingFenceRegex, "")
    if (s.firstOrNull() != '{' || !segHasKeyRegex.containsMatchIn(s)) return null

    val obj = runCatching { gatewayJson.parseToJsonElement(s) as? JsonObject }.getOrNull()
    val parts = if (obj != null) {
        obj.entries.filter { segKeyRegex.matches(it.key) }
            .sortedBy { it.key.filter(Char::isDigit).toIntOrNull() ?: 0 }
            .mapNotNull { (_, v) ->
                when {
                    v is JsonPrimitive && v.isString -> v.content
                    v is JsonObject -> v["text"].text
                    else -> null
                }
            }
    } else {
        val found = mutableListOf<Pair<Int, String>>()
        for (m in segPartialRegex.findAll(s)) {
            val n = m.groupValues[1].toIntOrNull() ?: 0
            found += n to decodeJsonStringFragment(m.groupValues[2])
            if (m.groupValues[3].isEmpty()) break // 没有收尾引号 = 被截断的最后一段
        }
        found.sortedBy { it.first }.map { it.second }
    }
    val joined = parts.filter { it.isNotEmpty() }.joinToString("")
    return joined.takeIf { it.isNotEmpty() }
}

private fun decodeJsonStringFragment(raw: String): String {
    val decoded = runCatching { (gatewayJson.parseToJsonElement("\"$raw\"") as? JsonPrimitive)?.content }.getOrNull()
    return decoded ?: raw.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\")
}

private val actCurtainRegex = Regex("<act_curtain\\b[^>]*>([\\s\\S]*?)</act_curtain\\s*>", RegexOption.IGNORE_CASE)
private val actCurtainStrayRegex = Regex("</?act_curtain\\b[^>]*>", RegexOption.IGNORE_CASE)
private val curtainEdgeWhitespaceRegex = Regex("^[ \t\r\n\u3000]+|[ \t\r\n\u3000]+$")

// 去掉 OVO 分幕外壳。幕间只剩空白时直接丢弃，避免幕标签自身的位置留下多余换行；
// 幕内首尾空白一并清理，幕内正文自然段落的换行保持不变。
private fun stripActCurtainTags(text: String): String {
    val sb = StringBuilder()
    var lastIndex = 0
    var hasPrevious = false
    for (m in actCurtainRegex.findAll(text)) {
        val gap = text.substring(lastIndex, m.range.first)
        if (!hasPrevious || gap.isNotBlank()) sb.append(gap)
        sb.append(m.groupValues[1].replace(curtainEdgeWhitespaceRegex, ""))
        lastIndex = m.range.last + 1
        hasPrevious = true
    }
    sb.append(text.substring(lastIndex))
    return actCurtainStrayRegex.replace(sb.toString(), "")
}

// 在 Markdown 行内代码/围栏代码之外查找真正的 HTML 标签，反引号数量必须跟开符完全一致。
private fun findTagOutsideCode(source: String, tagRegex: Regex, fromIndex: Int): Int {
    var i = fromIndex.coerceAtLeast(0)
    while (i < source.length) {
        if (source[i] == '`') {
            var runEnd = i + 1
            while (runEnd < source.length && source[runEnd] == '`') runEnd++
            val delimiterLen = runEnd - i
            var close = runEnd
            var matched = -1
            while (close < source.length) {
                val tick = source.indexOf('`', close)
                if (tick < 0) break
                var tickEnd = tick + 1
                while (tickEnd < source.length && source[tickEnd] == '`') tickEnd++
                if (tickEnd - tick == delimiterLen) {
                    matched = tickEnd
                    break
                }
                close = tickEnd
            }
            i = if (matched >= 0) matched else runEnd
            continue
        }
        if (source[i] == '<' && tagRegex.matchesAt(source, i)) return i
        i++
    }
    return -1
}

private fun openingTagRegex(tagName: String) = Regex("<$tagName(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
private fun closingTagRegex(tagName: String) = Regex("</$tagName\\s*>", RegexOption.IGNORE_CASE)

private fun findOpeningTagOutsideCode(text: String, tagName: String, fromIndex: Int = 0) =
    findTagOutsideCode(text, openingTagRegex(tagName), fromIndex)

private fun findClosingTagOutsideCode(text: String, tagName: String, fromIndex: Int = 0) =
    findTagOutsideCode(text, closingTagRegex(tagName), fromIndex)

private val preludeOpenerRegex = Regex("^\\s*<prelude(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)

// 修复 <prelude> 边界：真正 <content> 前没有闭合时补上闭合标签。
private fun repairPreludeBoundary(text: String): String {
    val opener = preludeOpenerRegex.find(text) ?: return text
    val contentStart = findOpeningTagOutsideCode(text, "content", opener.value.length)
    if (contentStart < 0) return text
    val closingStart = findClosingTagOutsideCode(text, "prelude", opener.value.length)
    return if (closingStart < 0 || closingStart >= contentStart) {
        text.substring(0, contentStart) + "</prelude>\n" + text.substring(contentStart)
    } else text
}

// 去掉成对标签块；遇到没闭合的开标签（断线或模型漏写）时做兜底：
// 思维链一般在 <content> 之前，若后面还有真正的 <content>，只剪到 <content> 为止保住正文；
// 若后面没有 <content>，说明是断线残留，剪到末尾。
private fun stripTagBlocks(text: String, tag: String): String {
    val name = tag.trim()
    if (name.isEmpty()) return text
    val escaped = Regex.escape(name)
    val paired = Regex("<$escaped(?:\\s[^>]*)?>[\\s\\S]*?</$escaped\\s*>", RegexOption.IGNORE_CASE)
    val opener = Regex("<$escaped(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    val isContent = name.equals("content", ignoreCase = true)
    var t = paired.replace(text, "")
    for (guard in 0 until 20) {
        val m = opener.find(t) ?: break
        val afterOpener = m.range.last + 1
        val contentStart = if (isContent) -1 else findOpeningTagOutsideCode(t, "content", afterOpener)
        t = if (contentStart >= 0) t.substring(0, m.range.first) + t.substring(contentStart)
        else {
            val cut = t.substring(0, m.range.first)
            return cut
        }
    }
    return t
}

// xxs_postscript（防截断插件留下的后记标签）跟思维链归一类，一并受 stripThinking 控制。
private fun applyTagFilter(text: String, options: CaptureTextFilterOptions): String {
    var t = text
    if (options.stripThinking) {
        t = repairPreludeBoundary(t)
        preludeOpenerRegex.find(t)?.let { opener ->
            val realContentStart = findOpeningTagOutsideCode(t, "content", opener.value.length)
            if (realContentStart >= 0) t = t.substring(realContentStart)
        }
        for (tag in listOf("thinking", "blend", "electric", "rainchain", "story-record", "xxs_postscript")) {
            t = stripTagBlocks(t, tag)
        }
    }
    if (options.stripImgthink) t = stripTagBlocks(t, "imgthink")
    if (options.stripComments) {
        t = t.replace(Regex("<!--[\\s\\S]*?-->"), "")
        val openComment = t.indexOf("<!--")
        if (openComment >= 0) t = t.substring(0, openComment) // 断线时可能留下未闭合的半截草稿
    }
    if (options.stripImgTags) {
        t = t.replace(Regex("^[ \t]*(?:title|image)###.*?###[ \t]*$", RegexOption.MULTILINE), "")
    }
    t = t.replace(Regex("[ \t]+$", RegexOption.MULTILINE), "").replace(Regex("\n{3,}"), "\n\n")
    t = t.replace(Regex("^(?:[ \t]*\n)+"), "").replace(Regex("\\s+$"), "")
    return t
}

// 只规范 <content> 正文内部的空行：段落之间最多保留一个空行；正文外的思维链/状态栏/生图模块原样保留。
private fun normalizeContentParagraphSpacing(text: String): String {
    val open = openingTagRegex("content").find(text) ?: return text
    val bodyStart = open.range.last + 1
    val closeIndex = text.indexOf("</content>", bodyStart)
    if (closeIndex < 0) return text
    val body = text.substring(bodyStart, closeIndex)
        .replace(Regex("\r\n?"), "\n")
        .replace(Regex("(?m)^[ \t\u3000]+$"), "")
        .trim()
        .replace(Regex("\n{3,}"), "\n\n")
        .split("\n\n")
        .map(String::trim)
        .filter(String::isNotEmpty)
        .joinToString("\n\n")
    return text.substring(0, bodyStart) + "\n" + body + "\n" + text.substring(closeIndex)
}

// 仅恢复 <content> 前的前置思维链结构（Phase/Step 小标题、编号条目），不触碰正文或后续生图思维链。
private fun formatPreludeSegments(text: String): String {
    if (text.isEmpty()) return text
    var p = text
    p = p.replace(Regex("[ \t]*(?=## Phase(?:【|\\s))"), "\n")
    p = p.replace(Regex("(## Phase【[^】]+】)[ \t]+"), "$1\n")
    p = p.replace(Regex("(## Phase )(\\S+)[ \t]+"), "$1$2\n")
    p = p.replace(Regex("[ \t]*(?=### Step \\d+\\.)"), "\n")
    p = p.replace(Regex("(### Step \\d+\\.\\s*\\S+)[ \t]+"), "$1\n")
    p = p.replace(Regex("[ \t]*(?=\\[(?:情绪快照|行为推断)]|【确定】)"), "\n")
    p = p.replace(Regex("(\\[(?:情绪快照|行为推断)]|【确定】)[ \t]+"), "$1\n")
    p = p.replace(Regex("(?<=[。；：])[ \t]*(?=\\d{1,2}\\.(?=[\\u4e00-\\u9fff【]))"), "\n")
    p = p.replace(Regex("([：])[ \t]*(?=\\d{1,2}\\.(?=[\\u4e00-\\u9fff【]))"), "$1\n")
    return p.replace(Regex("\n{3,}"), "\n\n").trim()
}

// 模型常把换行压成空格：正文段落只剩全角缩进，标签全挤在一行。按结构还原成可读的分行版本；
// 已经有换行的地方不会重复加，可重复执行。
private fun restoreBreaks(text: String): String {
    var t = text
    t = Regex("(<story-record(?:\\s[^>]*)?>)([\\s\\S]*?)(</story-record\\s*>)", RegexOption.IGNORE_CASE)
        .replace(t) { m -> m.groupValues[1] + formatPreludeSegments(m.groupValues[2]) + m.groupValues[3] }

    if (!t.contains("<content>")) return t

    val preludeContentIndex = t.indexOf("<content>")
    t = formatPreludeSegments(t.substring(0, preludeContentIndex)) + t.substring(preludeContentIndex)

    t = Regex("<content>[\\s\\u3000]*").replaceFirst(t, "<content>\n")
    val ci = t.indexOf("<content>")
    val ce = t.indexOf("</content>", ci)
    val head = t.substring(0, ci + 9)
    val body = if (ce >= 0) t.substring(ci + 9, ce) else t.substring(ci + 9)
    val tail = if (ce >= 0) t.substring(ce) else ""
    t = head + body.replace(Regex("\\s*\u3000{2}(?=\\S)"), "\n\n") + tail

    t = Regex("(\\S)([ \t]*)\n?[ \t]*<content>[ \t]*\n?").replaceFirst(t, "$1$2\n<content>\n")
    t = Regex("[ \t\r\n]*</content>[ \t]*\n?").replaceFirst(t, "\n</content>\n")
    t = Regex("([^\n])[ \t]*(:::newspaper)").replaceFirst(t, "$1\n$2")

    t = Regex("<ActionChoices>([\\s\\S]*?)</ActionChoices>[ \t]*\n?", RegexOption.IGNORE_CASE).replace(t) { m ->
        val raw = m.groupValues[1].trim()
        val items = (if (raw.contains('\n')) raw.split(Regex("\n+"))
        else raw.split(Regex("(?<=。”|！”|？”|。|！|？)[ \t]+(?=\\S)")))
            .map(String::trim).filter(String::isNotEmpty)
        "<ActionChoices> \n" + items.joinToString(" \n") + " </ActionChoices> \n"
    }

    t = t.replace(Regex("([^\n])[ \t]*<imgthink>"), "$1\n<imgthink>")
    t = t.replace(Regex("<imgthink>[ \t]*\n?[ \t]*"), "<imgthink> \n")
    t = t.replace(Regex("[ \t]*\n?[ \t]*</imgthink>[ \t]*\n?[ \t]*"), "\n</imgthink>\n")
    t = t.replace(Regex("(title###[^#]*###)[ \t]*\n?[ \t]*(?=image###)"), "$1\n")

    t = t.replace(Regex("\\s*(egg(?:room|msg|end)###)"), " \n$1")
    t = Regex("(eggend###)\\s*(?=<UpdateVariable>)").replaceFirst(t, "$1 \n")

    t = Regex("([^\n])[ \t]*(<UpdateVariable>)").replaceFirst(t, "$1 \n$2")
    t = Regex("<UpdateVariable>\\s*").replaceFirst(t, "<UpdateVariable> \n")
    t = Regex("</Analysis>\\s*(?=<LitMap>)").replaceFirst(t, "</Analysis> \n")

    return Regex("^\\s+").replaceFirst(t, "")
}
