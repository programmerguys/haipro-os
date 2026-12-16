package org.agentos.agent.home

import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.home.assistant.TakuLiveApps.Named
import org.junit.Assert.assertEquals
import org.junit.Test

class TakuLiveAppsTest {
  private fun app(pkg: String, vararg names: String) = Named("$pkg/.Main", pkg, names.first(), names.toList())

  private val red = app("com.xingin.xhs", "rednote", "小红书", "xiao hong shu")
  private val wechat = app("com.tencent.mm", "WeChat", "微信", "wei xin")
  private val weread = app("com.tencent.weread", "WeRead", "微信读书", "wei xin du shu")
  private val qq = app("com.tencent.mobileqq", "QQ")
  private val qqMusic = app("com.tencent.qqmusic", "QQ Music", "QQ音乐", "QQyin le")
  private val store = app("com.tencent.android.qqdownloader", "Tencent App Store", "应用宝", "ying yong bao")
  private val calculator = app("com.android.calculator2", "Calculator", "计算器", "ji suan qi")
  private val calendar = app("com.android.calendar", "Calendar", "日历", "ri li")
  private val googleCalendar = app("com.google.android.calendar", "Calendar", "日历", "ri li")
  private val maps = app("com.google.android.apps.maps", "Maps", "地图", "de tu")
  private val google = app("com.google.android.googlequicksearchbox", "Google")
  private val googleHome = app("com.google.android.apps.chromecast.app", "Google Home")
  private val whatsapp = app("com.whatsapp", "WhatsApp")
  private val outlook = app("com.microsoft.office.outlook", "Outlook")
  private val settings = app("com.android.settings", "Settings", "设置", "she zhi")
  private val all = listOf(
    red, wechat, weread, qq, qqMusic, store, calculator, calendar, googleCalendar, maps, google, googleHome,
    whatsapp, outlook, settings,
  )

  private fun packages(query: String, apps: List<Named> = all) = TakuLiveApps.match(query, apps).map { it.pkg }
  private fun assertOpens(app: Named, vararg queries: String) {
    for (query in queries) assertEquals(query, listOf(app.pkg), packages(query))
  }

  @Test fun eitherLanguageAndPinyinNameTheSameApp() {
    assertOpens(red, "小红书", "xiaohongshu", "rednote", "com.xingin.xhs", "Xiao Hong Shu")
    assertOpens(wechat, "WeChat", "微信", "weixin", "com.tencent.mm")
    assertOpens(calculator, "calculator", "计算器", "jisuanqi")
    assertOpens(wechat, "WeChat (微信)", "微信 WeChat")
  }

  @Test fun caseSpacingPunctuationWidthAndAccentsDoNotCount() {
    assertOpens(red, " RedNote. ", "red note", "RED-NOTE", "“小红书”", "小 红 书", "rédnote", "ｒｅｄｎｏｔｅ")
    assertOpens(wechat, "We Chat!", "《微信》")
  }

  @Test fun fillerWordsAreIgnoredInEitherLanguage() {
    assertOpens(wechat, "WeChat app", "the WeChat app", "微信应用", "微信 应用", "微信app", "微信 App")
    assertOpens(calculator, "计算器应用程序", "计算器软件", "Calculator application")
  }

  @Test fun fillerThatBelongsToANameIsKept() {
    assertOpens(store, "应用宝", "Tencent App Store")
    assertOpens(whatsapp, "WhatsApp", "whats app")
    assertEquals(emptyList<String>(), packages("WhatsApp", listOf(app("com.example.quiz", "Whats New"))))
    assertEquals(emptyList<String>(), packages("the app"))
    assertEquals(emptyList<String>(), packages("应用", listOf(wechat)))
  }

  @Test fun exactBeatsPrefixBeatsContains() {
    assertOpens(qq, "QQ", "qq")
    assertOpens(wechat, "微信")
    assertOpens(weread, "微信读书", "微信读")
    assertOpens(qqMusic, "QQ音乐", "音乐")
    assertEquals(listOf(wechat.pkg, weread.pkg), packages("微", listOf(wechat, weread, app("a.b", "小微"))))
    assertEquals(listOf("a.b"), packages("chat", listOf(wechat, app("a.b", "ChatGPT"))))
  }

  @Test fun equalFitsAreAllReturnedSoThatNothingIsLaunched() {
    assertEquals(listOf(calendar.pkg, googleCalendar.pkg), packages("calendar"))
    assertEquals(listOf(calendar.pkg, googleCalendar.pkg), packages("日历"))
    assertOpens(googleCalendar, "com.google.android.calendar", "Google Calendar")
  }

  @Test fun theMakerMayBeNamedOnlyByThePackage() {
    assertOpens(maps, "Google Maps", "the Google Maps app")
    assertOpens(outlook, "Microsoft Outlook")
    // Google Home's package has a part called "app", which must not count as a spoken word.
    assertOpens(google, "Google", "Google app", "the Google app")
  }

  @Test fun packagePartsAreNotJoinedIntoAccidentalWords() {
    assertEquals(emptyList<String>(), packages("mm", listOf(outlook)))
    assertOpens(wechat, "mm")
    assertOpens(red, "xhs")
  }

  @Test fun aNameThatFitsNothingOpensNothing() {
    for (query in listOf("", "  ", "...", "😀", "支付宝", "Spotify", "谷歌地图", "WeChat Work")) {
      assertEquals(query, emptyList<String>(), packages(query))
    }
  }

  @Test fun settingsOpenByEitherName() = assertOpens(settings, "Settings", "设置")

  @Test fun twoIconsWithOneNameAreOneApp() {
    val twin = Named("com.whatsapp/.Other", whatsapp.pkg, whatsapp.label, whatsapp.names)
    assertEquals(listOf(whatsapp.pkg), packages("WhatsApp", listOf(whatsapp, twin)))
  }
}
