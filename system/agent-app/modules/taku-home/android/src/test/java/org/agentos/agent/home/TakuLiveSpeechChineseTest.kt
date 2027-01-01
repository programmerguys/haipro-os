package org.agentos.agent.home

import org.agentos.agent.home.assistant.SpeechText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** What the local voice would leave out without a word is written out before it gets there. */
class TakuLiveSpeechChineseTest {
  private fun spoken(vararg pairs: Pair<String, String>) = pairs.forEach { (text, expected) -> assertEquals(text, expected, SpeechText.of(text)?.text) }

  @Test fun numbersAndTheirUnits() = spoken(
    "骑手距离您 4.3 公里。" to "骑手距离您四点三公里。",
    "骑手正在送货，距离您四点三公里。" to "骑手正在送货，距离您四点三公里。",
    "**4.3** km，约25min。" to "四点三公里，约二十五分钟。",
    "限速120km/h，面积120m²，体积3㎥。" to "限速一百二十公里每小时，面积一百二十平方米，体积三立方米。",
    "剩2h30min，每月20元/月。" to "剩两小时三十分钟，每月二十元每月。",
    "还有512MB，速度100Mbps，电池4700mAh。" to "还有五百一十二兆，速度一百兆每秒，电池四千七百毫安时。",
    "全角４．３公里，５０％。" to "全角四点三公里，百分之五十。",
    "iPhone 5s连着4g网络，看4k视频。" to "iPhone 五ess连着四G网络，看四K视频。",
  )

  @Test fun amounts() = spoken(
    "共10000元，10010元，100200300元，1,234,567人。" to "共一万元，一万零一十元，一亿零二十万零三百元，一百二十三万四千五百六十七人。",
    "0.05和3.50，10个，110个，1200000个。" to "零点零五和三点五零，十个，一百一十个，一百二十万个。",
    "2个，22个，第2个，2月，2号线，2万，200米，2.5米。" to "两个，二十二个，第二个，二月，二号线，两万，两百米，二点五米。",
    "约¥3.5万，$10-20，€15。" to "约三点五万元，十到二十美元，十五欧元。",
    "100%，涨12.5‰，跌了-2.1%。" to "百分之百，涨千分之十二点五，跌了负百分之二点一。",
  )

  @Test fun signsBetweenNumbers() = spoken(
    "今天-5℃到3℃，明天-3~5度，后天-10℃~-5℃。" to "今天负五度到三度，明天负三到五度，后天负十度到负五度。",
    "价格10-20元，3～5天到，湿度60%-70%。" to "价格十到二十元，三到五天到，湿度百分之六十到百分之七十。",
    "完成了3/4，第1/3页，1½杯。" to "完成了四分之三，第一页，共三页，一又二分之一杯。",
    "主队以3-2获胜，画面16:9。" to "主队以三比二获胜，画面十六比九。",
    "算式3×4=12，5-3=2，10÷2=5。" to "算式三乘四等于十二，五减三等于二，十除以二等于五。",
    "音量+5，温度>30，误差±3，1.2×速度。" to "音量加五，温度大于三十，误差正负三，一点二倍速度。",
  )

  @Test fun datesAndTimes() = spoken(
    "到期2026/12/17，1998年，90后，2020-2026年。" to "到期二零二六年十二月十七日，一九九八年，九零后，二零二零年到二零二六年。",
    "会议12/17（周四）2:30 PM。" to "会议十二月十七日，周四，下午两点三十分。",
    "营业9:00-21:30，现在00:05，用时12:00:30。" to "营业九点到二十一点三十分，现在零点零五分，用时十二点零分三十秒。",
    "周一-周五。" to "周一到周五。",
  )

  @Test fun codesAreReadDigitByDigit() = spoken(
    "手机13812345678，客服400-123-4567。" to "手机幺三八，幺二三四，五六七八，客服四零零，幺二三，四五六七。",
    "取餐码0826，验证码是839201，302房间。" to "取餐码零八二六，验证码是八三九二零幺，三零二房间。",
    "航班CA1234，G7次，拨打95588。" to "航班C A幺二三四，G七次，拨打九五五八八。",
    "版本1.2.3，地址192.168.1.4。" to "版本一点二点三，地址幺九二点幺六八点幺点四。",
    "电话打了15分钟，有10086条。" to "电话打了十五分钟，有一万零八十六条。",
  )

  @Test fun lettersAreNamed() = spoken(
    "T恤在B站，Q3财报，A4纸。" to "tee恤在B站，cue三财报，A四纸。",
    "VIP和AI都OK，what's a Wi-Fi。" to "V I P和AI都OK，what's A Wi Fi。",
    "文件a.pdf，C++，x²。" to "文件A点pdf，C加加，X的平方。",
  )

  @Test fun otherSigns() = spoken(
    "第①步，Ⅲ期。①打开②关闭" to "第一步，三期。一，打开，二，关闭。",
    "小明&小红，@张三（同事）。" to "小明和小红，艾特张三，同事。",
    "《さくら》很好听，马上～" to "《外文》很好听，马上。",
  )

  @Test fun nothingIsLeftToTheVoiceToSkip() {
    val silent = Regex("[0-9０-９%％℃°‰+=×÷±~～&²³①-⑳Ⅰ-Ⅻ]|(?<![A-Za-z'])[a-zQSTWY](?![A-Za-z'])")
    listOf(
      "温度25.0°，北纬39.9°，坐标(3,4)，x=5，1/2和3/4，5~10%，1w个，3k元，A-1，B2-3，1+1=2。", "1. 打开\n2、关闭\n3)返回\n- 4个", "时间是25:70，编号12-3-4567，2026-13-45，0，00，1.2.，.5，5.，1,23。",
      "中１2３四5.6.7八9%十~", "共99999999999999999999个，1e5，0x1F，№5，㎏，½，10³。",
    ).forEach { text ->
      val spoken = SpeechText.of(text)!!.text
      assertFalse("$text -> $spoken", silent.containsMatchIn(spoken))
    }
  }
}
