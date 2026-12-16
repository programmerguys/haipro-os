package org.agentos.agent.home.rig

import io.github.colonelpanic8.freefall.control.ScreenPoint
import org.agentos.agent.home.rig.RigActivity.Page
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Real terminals. Each test is skipped unless its terminal was put on the emulator first:
 * the Termux debug APK, or xterm.js and xterm.css in /data/local/tmp.
 */
internal class TerminalTest {
  @get:Rule val rig = TakuLiveRig()

  private fun expectSoon(wanted: String, millis: Long = 5_000, read: () -> String) {
    val end = System.currentTimeMillis() + millis
    while (read() != wanted && System.currentTimeMillis() < end) Thread.sleep(100)
    assertEquals(wanted, read())
  }

  @Test fun termuxRunsWhatWasTyped() {
    assumeTrue(rig.shell("pm list packages com.termux").contains("com.termux"))
    rig.shell("am force-stop com.termux")
    rig.shell("am start -W -n com.termux/.app.TermuxActivity")
    rig.untilFront("com.termux")
    fun file(name: String) = rig.shell("run-as com.termux cat files/home/$name").trim()
    // The first start unpacks its file system.
    val end = System.currentTimeMillis() + 60_000
    while (!rig.shell("run-as com.termux ls files/usr/bin/bash").contains("usr/bin/bash") && System.currentTimeMillis() < end) Thread.sleep(500)
    Thread.sleep(4_000)
    rig.shell("run-as com.termux rm -f files/home/a.txt files/home/b.txt")
    rig.tap(ScreenPoint(540, 900))
    Thread.sleep(1_000)
    rig.type("echo 'Hi 你好 #1' > a.txt")
    rig.press("return")
    expectSoon("Hi 你好 #1") { file("a.txt") }
    rig.type("sleep 600")
    rig.press("return")
    Thread.sleep(1_000)
    rig.hotkey("ctrl", "c")
    rig.type("echo wrong")
    rig.press("backspace")
    rig.hotkey("ctrl", "u")
    rig.type("echo back > b.txt")
    rig.press("return")
    expectSoon("back") { file("b.txt") }
    rig.press("up")
    rig.shot("after")
  }

  @Test fun aWebTerminalTakesTextEnterAndCtrlC() {
    val script = rig.shell("cat /data/local/tmp/xterm.js")
    assumeTrue(script.length > 100_000)
    val style = rig.shell("cat /data/local/tmp/xterm.css")
    rig.show(Page.WEB)
    rig.web("document.body.innerHTML = '<div id=term style=\"height:300px\"></div>'; 1")
    rig.web("const s = document.createElement('style'); s.textContent = ${JSONObject.quote(style)}; document.head.append(s); 1")
    rig.web("$script; 1")
    rig.web("window.sent = ''; window.term = new Terminal({cols: 40, rows: 12}); term.open(document.getElementById('term')); " +
      "term.onData(d => { sent += d; term.write(d.replace('\\r', '\\r\\n')) }); 1")
    rig.tap(rig.webCenter("term"))
    rig.type("echo 'Hi 你好 #1'")
    expectSoon("echo 'Hi 你好 #1'") { rig.web("sent") }
    rig.press("return")
    rig.type("top")
    rig.hotkey("ctrl", "c")
    rig.press("backspace")
    rig.press("up")
    rig.shot("after")
    expectSoon("echo 'Hi 你好 #1'\\rtop\\u0003\\u007f\\u001b[A") {
      rig.web("sent.replace(/[\\x00-\\x1f\\x7f]/g, c => c === '\\r' ? '\\\\r' : '\\\\u' + c.charCodeAt(0).toString(16).padStart(4, '0'))")
    }
  }
}
