package org.agentos.agent.home.assistant

import java.text.Normalizer

/**
 * Writes out, in Chinese, what a voice drops or misreads inside a Chinese reply: numbers, units, signs and single
 * letters. The local voice skips every character it has no sound for, so nothing with a meaning may be left to it.
 *
 * The rules and their order follow the Chinese part of WeTextProcessing (https://github.com/wenet-e2e/WeTextProcessing).
 */
internal object SpokenChinese {
  fun of(text: String): String = rules.fold(text.map(::plain).joinToString("")) { result, rule -> rule.pattern.replace(result, rule.say) }

  private class Rule(val pattern: Regex, val say: (MatchResult) -> CharSequence)

  private const val NUMBER = "\\d+(?:\\.\\d+)?"
  private const val HAN = "\\p{IsHan}"
  private const val DIGITS = "零一二三四五六七八九"
  private const val PLACES = " 十百千"
  private val GROUPS = listOf("", "万", "亿", "万亿")

  /** What follows a count. A number in front of it is an amount, not a code, and 2 is 两. */
  private const val COUNTED = "个|只|次|天|周|年(?!级)|位|名|条|张|件|杯|本|台|部|辆|家|间|份|款|项|页|步|句|遍|场|块|元|公里|米|厘米|毫米|公斤|克|升|毫升|吨|" +
    "小时|分钟|秒|毫秒|倍|种|组|对|双|套|把|根|颗|座|棵|头|支|瓶|盒|包|袋|碗|盘|片|顿|趟|轮|度|人|平方|立方|英寸|百|千|万|亿"

  private val units = mapOf(
    "km" to "公里", "m" to "米", "dm" to "分米", "cm" to "厘米", "mm" to "毫米", "μm" to "微米", "um" to "微米", "nm" to "纳米",
    "km^2" to "平方公里", "m^2" to "平方米", "cm^2" to "平方厘米", "mm^2" to "平方毫米", "m^3" to "立方米", "cm^3" to "立方厘米",
    "m2" to "平方米", "m3" to "立方米", "km2" to "平方公里",
    "kg" to "公斤", "g" to "克", "mg" to "毫克", "t" to "吨", "L" to "升", "l" to "升", "ml" to "毫升", "mL" to "毫升",
    "h" to "小时", "min" to "分钟", "mins" to "分钟", "s" to "秒", "ms" to "毫秒",
    "W" to "瓦", "w" to "万", "k" to "千", "kW" to "千瓦", "kWh" to "度电", "V" to "伏", "mA" to "毫安", "mAh" to "毫安时", "Wh" to "瓦时", "Ω" to "欧姆",
    "Hz" to "赫兹", "kHz" to "千赫兹", "MHz" to "兆赫兹", "GHz" to "吉赫兹", "dB" to "分贝", "M" to "兆", "MB" to "兆", "Mbps" to "兆每秒",
    "fps" to "帧", "px" to "像素", "rpm" to "转每分钟", "bpm" to "次每分钟", "kcal" to "千卡", "kJ" to "千焦", "kPa" to "千帕", "hPa" to "百帕", "mmHg" to "毫米汞柱",
    "°C" to "度", "°c" to "度", "°F" to "华氏度", "°" to "度",
  )
  /** Not the weight in "4g网络" or the thousands in "4k视频". */
  private val other = mapOf("g" to "网|信号", "k" to "视频|屏|画质|分辨|电影|高清")
  private val unit = units.keys.sortedByDescending(String::length).joinToString("|") { Regex.escape(it) + (other[it]?.let { next -> "(?!\\s?(?:$next))" } ?: "") }

  private val currencies = mapOf("¥" to "元", "￥" to "元", "$" to "美元", "US$" to "美元", "HK$" to "港元", "€" to "欧元", "£" to "英镑")
  private val greek = mapOf(
    'α' to "阿尔法", 'β' to "贝塔", 'γ' to "伽马", 'δ' to "德尔塔", 'Δ' to "德尔塔", 'θ' to "西塔", 'λ' to "兰姆达", 'μ' to "缪",
    'π' to "派", 'σ' to "西格玛", 'Σ' to "西格玛", 'φ' to "斐", 'ω' to "欧米伽", 'Ω' to "欧米伽",
  )

  /** Single letters the local voice takes for a sound instead of a name. It says the other capitals correctly. */
  private val letters = mapOf("Q" to "cue", "S" to "ess", "T" to "tee", "W" to "double you", "Y" to "why")
  /** Two capitals it does not spell by itself when there is a vowel among them, unless they are words or known to it. */
  private val words = setOf(
    "NO", "GO", "ON", "IN", "TO", "UP", "MY", "WE", "BY", "DO", "OF", "AT", "IS", "BE", "ME", "HE", "SO", "OR", "HI",
    "AI", "ID", "IP", "IT", "OK", "UI", "US", "UK", "EU",
  )
  private val spelled = setOf("VIP", "LED", "APK", "OTA", "ETC", "SOS", "AQI", "IPO", "ICU", "ANC", "EMS", "FAQ", "OLED", "QLED")
  private val roman = mapOf("II" to "2", "III" to "3", "IV" to "4", "VII" to "7", "VIII" to "8", "IX" to "9")

  private val rules = buildList {
    fun rule(pattern: String, say: (MatchResult) -> CharSequence) = add(Rule(Regex(pattern), say))
    fun rule(pattern: String, say: String) = rule(pattern) { say }

    // Bold print may stand between a number and its unit.
    rule("\\*{2,}|`+|~{2,}|(?<!\\d)\\*|\\*(?!\\d)", "")
    rule("第([①-⑳])") { "第${number(it.groupValues[1][0])}" }
    rule("([^\\s，。！？；：、])?([①-⑳❶-❿])\\s?") { it.groupValues[1] + (if (it.groupValues[1].isEmpty()) "" else "，") + number(it.groupValues[2][0]) + "，" }
    rule("(?<![A-Za-z])(?:II|III|IV|VII|VIII|IX)(?![A-Za-z])") { roman.getValue(it.value) }
    rule("(\\d)\\s?([½⅓⅔¼¾])") { it.groupValues[1] + "又" + it.groupValues[2] }
    rule("[½⅓⅔¼¾]") { Normalizer.normalize(it.value, Normalizer.Form.NFKC).replace('⁄', '/') }
    rule("(?<![\\d,.])\\d{1,3}(?:,\\d{3})+(?![\\d,])") { it.value.replace(",", "") }

    // Dates and times
    rule("(?<![\\d.])([12]\\d{3})([-/.])(\\d{1,2})\\2(\\d{1,2})(?!\\d|\\.\\d)") {
      val (year, _, month, day) = it.destructured
      if (month.toInt() in 1..12 && day.toInt() in 1..31) "${year}年${month.toInt()}月${day.toInt()}日" else it.value
    }
    rule("(?<![\\d-])((?:19|20)\\d{2})-(0[1-9]|1[0-2])(?![\\d-])") { "${it.groupValues[1]}年${it.groupValues[2].toInt()}月" }
    rule("(?<![\\d/])(1[0-2]|0?[1-9])/([12]\\d|3[01]|0?[1-9])(?:[日号]|(?=\\s?[（(]?(?:周|星期|上午|下午|早上|晚上|中午|凌晨)))") {
      "${it.groupValues[1].toInt()}月${it.groupValues[2].toInt()}日"
    }
    rule("(?<!\\d)((?:19|20)\\d{2})\\s?[-~—]\\s?(?=(?:19|20)\\d{2}年)") { "${it.groupValues[1]}年到" }
    rule("(?<!\\d)((?:1[6-9]|20)\\d{2})\\s?年") { digits(it.groupValues[1]) + "年" }
    rule("(?<=(?:周|星期)[一二三四五六日天])\\s?[-~—]+\\s?(?=周|星期)", "到")
    rule("(?<!\\d)(\\d{2})年(?=\\d{1,2}月)") { digits(it.groupValues[1]) + "年" }
    rule("(?<!\\d)([5-9]0|00)后(?![面来退续天台端])") { digits(it.groupValues[1]) + "后" }
    rule("((?:比分|比例|画面|宽高比|长宽比)(?:[是为：:]|\\s){0,3}|以\\s?)(\\d+)\\s?[-:：]\\s?(\\d+)") {
      it.groupValues[1] + cardinal(it.groupValues[2]) + "比" + cardinal(it.groupValues[3])
    }
    rule("(?<=[:：][0-5]\\d)\\s*[-~—]+\\s*(?=\\d{1,2}[:：][0-5]\\d)", "到")
    rule("(?<![\\d:：])([01]?\\d|2[0-4])[:：]([0-5]\\d)(?:[:：]([0-5]\\d))?(?:\\s?([AaPp])\\.?[Mm]\\b\\.?)?(?![\\d:：])", ::time)
    rule("(?<=\\d):(?=\\d)", "比")

    // Numbers that are read digit by digit
    rule("(?<![\\d.])(\\+?86[- ]?)?(1[3-9]\\d)[- ]?(\\d{4})[- ]?(\\d{4})(?!\\d|\\.\\d)") {
      val (country, first, second, third) = it.destructured
      (if (country.isEmpty()) "" else "加八六，") + listOf(first, second, third).joinToString("，", transform = ::code)
    }
    rule("(?<![\\d.])(0\\d{2,3}|400|800)-?(\\d{3,4})-?(\\d{4})(?!\\d|\\.\\d)") { it.groupValues.drop(1).joinToString("，", transform = ::code) }
    rule("(?<![\\d.-])\\d+(?:-\\d+){2,}(?![\\d-])") { it.value.split('-').joinToString("，") { part -> if (part.length > 2) code(part) else cardinal(part) } }
    rule(
      "((?:[验校]证码|取[件餐货]码|密码|口令|[单编尾房工学账卡]号|房间号?|航班号?|车次|车牌号?|号码|电话|手机号?|热线|拨打|致电|报警|急救|客服|邮编|QQ号?|代码|端口号?|PIN码?)" +
        "(?:[是为：:]|\\s){0,3}$HAN?[A-Za-z]{0,3})(\\d{2,}(?:[- ]\\d{2,})*)(?![\\d%]|\\.\\d|\\s?(?:$COUNTED))",
    ) { it.groupValues[1] + it.groupValues[2].split('-', ' ').joinToString("，", transform = ::code) }
    rule("(?<!\\d)(?:9[56]\\d{3}|100(?:86|10|00)|12[13]\\d{2})(?!\\d|[.,]\\d|\\s?(?:$COUNTED|$unit))") { code(it.value) }
    rule("(?<=[A-Za-z])(?<!\\d[xX])\\d{3,}(?!\\d|\\.\\d|\\s?(?:$COUNTED|$unit))") { code(it.value) }
    rule("(?<=[GDCZTK])\\d{1,4}(?=次)") { code(it.value) }
    rule("(?<!\\d)\\d{3,4}(?=号?(?:室|房))") { code(it.value) }
    rule("(?<![\\d.])0\\d+(?!\\d|\\.\\d)") { code(it.value) }
    rule("(?<![\\d.])\\d{9,}(?!\\d|\\.\\d|\\s?(?:$COUNTED))") { if (it.value.endsWith("0000")) it.value else code(it.value) }
    rule("(?<![\\d.])\\d+(?:\\.\\d+){2,}(?!\\d)") {
      val parts = it.value.split('.')
      // An address of the internet, or a version.
      parts.joinToString("点", transform = if (parts.any { part -> part.length > 2 }) ::code else ::cardinal)
    }

    // Money, shares and measures
    rule("((?:US|HK)?[$¥￥€£])\\s?($NUMBER)(?:\\s?[-~—]\\s?[$¥￥€£]?($NUMBER))?\\s?([百千万亿kK]?)元?") {
      val (sign, from, to, many) = it.destructured
      from + (if (to.isEmpty()) "" else "到$to") + (if (many.equals("k", true)) "千" else many) + currencies.getValue(sign)
    }
    rule("((?<![A-Za-z\\d])-)?($NUMBER)%?\\s?[-~—到至]\\s?(-?)($NUMBER)\\s?%") {
      val (minus, from, otherMinus, to) = it.destructured
      "${share(minus, from)}到${share(otherMinus, to)}"
    }
    rule("((?<![A-Za-z\\d])-)?($NUMBER)\\s?%") { share(it.groupValues[1], it.groupValues[2]) }
    rule("($NUMBER)\\s?‰") { "千分之${it.groupValues[1]}" }
    rule("([A-Za-z] ?)?(?<![\\d.])($NUMBER)\\s?($unit)(?![A-Za-z])") {
      val (name, number, unit) = it.destructured
      // The s in "iPhone 5s" is no second.
      if (name.isNotEmpty() && unit.length == 1 && unit[0].isLetter()) it.value else name + number + units.getValue(unit)
    }
    rule("(?<![A-Za-z])(?:[kcm]?m)\\^[23]") { units[it.value] ?: it.value }
    rule("°\\s?[Cc]?", "度")
    rule("(?<=[${HAN}Bb])\\s?/\\s?($unit)(?![A-Za-z])") { "每" + units.getValue(it.groupValues[1]) }
    rule("(?<=[元块角度次米克升页个人斤])\\s?/\\s?(?=[年月周天日次人个件位斤公小分秒平升吨米晚])", "每")

    // Fractions, ranges and calculations
    rule("第\\s?(\\d+)\\s?/\\s?(\\d+)\\s?([页步个题章集项关轮局]?)") {
      val (at, all, what) = it.destructured
      "第${cardinal(at)}$what，共${cardinal(all)}$what"
    }
    rule("(?<![\\d/.])(\\d+)\\s?/\\s?(\\d+)(?![\\d/]|\\.\\d)") {
      val (part, whole) = it.destructured
      if (part.padStart(whole.length, '0') < whole.padStart(part.length, '0')) "${cardinal(whole)}分之${cardinal(part)}" else "$part、$whole"
    }
    rule("(?<=\\d)\\s?-\\s?(?=$NUMBER\\s?=)", "减")
    rule("(?<=\\d)($HAN{0,4})\\s?(?:[-~]|—{1,2})\\s?(?=第?[-+]?\\d)") { it.groupValues[1] + "到" }
    rule("(?<=[A-Za-z])-(?=[A-Za-z\\d])", " ")
    rule("(?<![A-Za-z\\d])-(?=\\d)", "负")
    rule("(?:大?约\\s?)?~\\s?(?=\\d)", "约")
    rule("(?<=\\d)\\s?[x×X](?![A-Za-z\\d]|\\s\\d)", "倍")
    rule("(?<=\\d)\\s?[x×X*]\\s?(?=\\d)|\\s?×\\s?", "乘")
    rule("\\s?÷\\s?", "除以")
    rule("\\s?±\\s?", "正负")
    rule("\\s?(?:≥|>=)\\s?", "大于等于")
    rule("\\s?(?:≤|<=)\\s?", "小于等于")
    rule("\\s?>\\s?(?=\\d)", "大于")
    rule("\\s?<\\s?(?=\\d)", "小于")
    rule("\\s?≈\\s?", "约等于")
    rule("\\s?≠\\s?", "不等于")
    rule("\\s?={1,2}\\s?", "等于")
    rule("\\+", "加")

    // Whatever is still written in digits
    rule("(?:(?<=$HAN) )?(?<!\\d|第|第 |\\.)2(?=(?:到$NUMBER)?\\s?(?:$COUNTED))(?: (?=$HAN))?", "两")
    rule("(?:(?<=$HAN) )?(\\d+)(?:\\.(\\d+))?(?: (?=$HAN))?") {
      cardinal(it.groupValues[1]) + if (it.groupValues[2].isEmpty()) "" else "点" + digits(it.groupValues[2])
    }

    // Other signs
    rule("\\^二", "的平方")
    rule("\\^三", "的立方")
    rule("(?<=$HAN)\\s?/\\s?(?=$HAN)|(?<=[A-Za-z$HAN])\\s?/\\s?(?=[A-Za-z$HAN])", "、")
    rule("(?<=$HAN)\\s?&\\s?|\\s?&\\s?(?=$HAN)", "和")
    rule("@(?=$HAN)", "艾特")
    rule("(?<=[A-Za-z])#", " sharp")
    rule("\\s?[（(]\\s?", "，")
    rule("\\s?[）)](?=\\s*(?:[，。！？；：、,.!?;:）)]|$))", "")
    rule("\\s?[）)]\\s?", "，")
    rule("(?<=[\\p{L}])\\s?[-~]+\\s?(?=[\\p{L}])", "，")
    rule("[-~]+", " ")
    rule("(?<=[A-Za-z])\\.(?=[A-Za-z]{2})", "点")

    // Letters
    rule("(?<![A-Za-z'’])[A-Z]{2,4}(?![A-Za-z'’])") {
      val spell = if (it.value.length == 2) it.value !in words && it.value.any("AEIOUY"::contains) else it.value in spelled
      if (spell) it.value.toList().joinToString(" ") else it.value
    }
    rule("(?<![A-Za-z'’])[A-Za-z](?![A-Za-z'’])") { it.value.uppercase().let { name -> letters[name] ?: name } }
    rule("[${greek.keys.joinToString("")}]") { greek.getValue(it.value[0]) }
    // No voice here reads other scripts, and a gap would change the sentence.
    rule("[\\p{L}&&[^\\p{IsHan}\\p{IsLatin}]][\\p{L}\\p{M}ー&&[^\\p{IsHan}\\p{IsLatin}]]*", "外文")
  }

  /** One character as it can be typed. Chinese punctuation keeps its width. */
  private fun plain(c: Char): String = when (c) {
    in '０'..'９', in 'Ａ'..'Ｚ', in 'ａ'..'ｚ', in "％＋－／＝．～＠＆＄＞＜＊" -> (c - 0xFEE0).toString()
    '　', ' ' -> " "
    '〇' -> "零"
    '−', '–', '‒', '‑', '﹣' -> "-"
    '〜', '∼' -> "~"
    '²' -> "^2"
    '³' -> "^3"
    '№' -> "编号"
    '⁄' -> "/"
    'µ' -> "μ"
    in 'Ⅰ'..'Ⅻ', in 'ⅰ'..'ⅻ' -> number(c)
    '℃', '℉', in '㍱'..'㏟' -> Normalizer.normalize(c.toString(), Normalizer.Form.NFKC).replace(Regex("(?<=m)(?=[23])"), "^")
    in '⼀'..'⿟', in '豈'..'﫿' -> Normalizer.normalize(c.toString(), Normalizer.Form.NFKC)
    in 'À'..'ž' -> Normalizer.normalize(c.toString(), Normalizer.Form.NFD).take(1)
    else -> c.toString()
  }

  private fun number(c: Char) = Character.getNumericValue(c).toString()

  private fun time(match: MatchResult): String {
    val (hour, minute, second, half) = match.destructured
    val h = hour.toInt()
    val part = when {
      half.isEmpty() || h > 12 -> ""
      half.equals("p", true) -> "下午"
      h == 12 -> "凌晨"
      else -> "上午"
    }
    return part + (if (h == 2) "两" else cardinal(hour)) + "点" +
      (if (minute == "00" && second.isEmpty()) "" else sixtieth(minute) + "分") + (if (second.isEmpty()) "" else sixtieth(second) + "秒")
  }

  private fun sixtieth(value: String) = (if (value[0] == '0' && value != "00") "零" else "") + cardinal(value)

  private fun share(minus: String, number: String) = (if (minus.isEmpty()) "百分之" else "负百分之") + if (number == "100") "百" else number

  private fun digits(number: String) = number.map { DIGITS[it - '0'] }.joinToString("")

  /** As people read out phone numbers and codes, where 一 is too easily taken for 七. */
  private fun code(number: String) = digits(number).replace('一', '幺')

  private fun cardinal(number: String): String {
    val value = number.trimStart('0').ifEmpty { return "零" }
    if (value.length > 16) return code(value)
    val groups = value.reversed().chunked(4) { it.reversed().toString() }
    val text = StringBuilder()
    var zero = false
    for (at in groups.indices.reversed()) {
      val group = groups[at]
      group.forEachIndexed { i, c ->
        if (c == '0') zero = text.isNotEmpty() else {
          if (zero) text.append('零')
          zero = false
          text.append(DIGITS[c - '0'])
          if (i < group.length - 1) text.append(PLACES[group.length - 1 - i])
        }
      }
      if (group.any { it != '0' }) {
        text.append(GROUPS[at])
        zero = false
      }
    }
    if (text.startsWith("一十")) text.deleteCharAt(0)
    if (text.length > 1 && text[0] == '二' && text[1] in "百千万亿") text.setCharAt(0, '两')
    return text.toString()
  }
}
