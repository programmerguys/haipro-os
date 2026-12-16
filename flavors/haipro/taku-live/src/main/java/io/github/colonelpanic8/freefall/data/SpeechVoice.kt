package io.github.colonelpanic8.freefall.data

/** Who reads the replies aloud. The voices with a [fishId] are public Fish Audio voices and need the user's key. */
enum class SpeechVoice(
    val label: String,
    val fishId: String?,
) {
    /** The default: it answers at once and needs no network. */
    PHONE("本机声音", null),
    STUDENT("女大学生", "5c353fdb312f4888836a9a5680099ef0"),
    HONG_KONG_DUB("经典港片配音", "ef1550af3f524846ac0413c7934e572a"),
    RADIO_HOST("磁性电台女生", "213197c413fa4f158ca451b093914428"),
    NEIGHBOUR("温柔邻家", "faccba1a8ac54016bcfc02761285e67f"),
    LIVELY("活力女声", "bf6c479f5a384b8d857310030035824b"),
    TONY_LEUNG("无间道梁朝伟", "5472806bfdbd48d3b10bc4a554b8b480"),
    ANDY_LAU("无间道刘德华", "f323df466afd4a2cba08676f95b2ed66"),
    ;

    companion object {
        fun named(name: String?): SpeechVoice? = entries.firstOrNull { it.name == name }
    }
}
