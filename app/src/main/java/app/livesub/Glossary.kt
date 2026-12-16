package app.livesub

/**
 * 自定义词表：让通义千问把人名、歌名等专有名词按指定写法翻译。
 *
 * 每行一条：`原文 = 中文 = English`。英文那一列可以不写（翻成英语、丹麦语时这条就不用）。
 * `#` 开头的行是注释，全角“＝”也可以。
 *
 * 只对通义千问有效：同传（qwen3.8）在建立连接时整表发过去；
 * 文字翻译（qwen-mt-flash，用于临时译文）只带这句话里出现的词条。Gemini 和全本地模式不支持。
 */
class Glossary(val entries: List<Entry>) {

    data class Entry(val source: String, val zh: String, val en: String)

    /** 目标语言对应的写法；没有就返回空。langCode 是 Prefs.LANG_CODES 里的代码。 */
    private fun Entry.target(langCode: String): String =
        if (langCode.startsWith("zh")) zh else en

    /** 发给同传接口的“原文 → 译文”表，最多 [MAX_PHRASES] 条。 */
    fun phrases(langCode: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (e in entries) {
            val t = e.target(langCode)
            if (t.isNotEmpty() && e.source !in map) map[e.source] = t
            if (map.size >= MAX_PHRASES) break
        }
        return map
    }

    /** 这句话里出现的词条（比较时忽略空格），给文字翻译接口用。 */
    fun matching(text: String, langCode: String, limit: Int = MAX_TERMS): List<Pair<String, String>> {
        val plain = text.filterNot { it.isWhitespace() }
        if (plain.isEmpty()) return emptyList()
        val hits = entries.filter {
            it.target(langCode).isNotEmpty() && plain.contains(it.source.filterNot { c -> c.isWhitespace() })
        }
        // 长的优先：“이동해”命中时不要再单独给“동해”
        val kept = ArrayList<Entry>()
        for (e in hits.sortedByDescending { it.source.length }) {
            if (kept.none { it.source.contains(e.source) }) kept += e
            if (kept.size >= limit) break
        }
        return kept.map { it.source to it.target(langCode) }
    }

    companion object {
        const val MAX_PHRASES = 1000
        const val MAX_TERMS = 10

        fun parse(text: String): Glossary {
            val list = ArrayList<Entry>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.replace('＝', '=').split('=').map { it.trim() }
                if (parts.size < 2 || parts[0].isEmpty()) continue
                val zh = parts[1]
                val en = parts.getOrElse(2) { "" }
                if (zh.isEmpty() && en.isEmpty()) continue
                list += Entry(parts[0], zh, en)
            }
            return Glossary(list)
        }

        /** 默认词表：Super Junior 及 D&E 的成员、粉丝名、常见歌名和直播常用词。 */
        val DEFAULT = """
            # 格式：原文 = 中文 = English（英文可以不写）
            # 容易和日常用语撞车的词别单独写（例如“시원”也是“凉快”），可以写成“시원이”或全名
            # Format: source = Chinese = English (English is optional)

            # 团体 / Groups
            슈퍼주니어 = Super Junior = Super Junior
            슈주 = SJ = SJ
            동해&은혁 = D&E = D&E
            디앤이 = D&E = D&E
            은해 = 赫海 = EunHae
            규리예 = K.R.Y. = K.R.Y.
            엘프 = E.L.F. = E.L.F.

            # 成员艺名 / Members
            이특 = 利特 = Leeteuk
            희철 = 希澈 = Heechul
            예성 = 艺声 = Yesung
            강인이 = 强仁 = Kangin
            신동 = 神童 = Shindong
            성민 = 晟敏 = Sungmin
            은혁 = 银赫 = Eunhyuk
            동해 = 东海 = Donghae
            시원이 = 始源 = Siwon
            려욱 = 厉旭 = Ryeowook
            규현 = 圭贤 = Kyuhyun
            한경 = 韩庚 = Hangeng
            기범 = 起范 = Kibum
            조미 = 周觅 = Zhou Mi
            헨리 = 刘宪华 = Henry

            # 成员本名 / Real names
            박정수 = 朴正洙 = Park Jung-su
            김희철 = 金希澈 = Kim Hee-chul
            김종운 = 金钟云 = Kim Jong-woon
            종운 = 钟云 = Jong-woon
            김영운 = 金英云 = Kim Young-woon
            신동희 = 申东熙 = Shin Dong-hee
            이성민 = 李晟敏 = Lee Sung-min
            이혁재 = 李赫宰 = Lee Hyuk-jae
            혁재 = 赫宰 = Hyuk-jae
            이동해 = 李东海 = Lee Dong-hae
            최시원 = 崔始源 = Choi Si-won
            김려욱 = 金厉旭 = Kim Ryeo-wook
            조규현 = 曹圭贤 = Cho Kyu-hyun

            # Super Junior 歌曲 / Songs
            쏘리 쏘리 = Sorry, Sorry = Sorry, Sorry
            미인아 = Bonamana = Bonamana
            미스터 심플 = Mr. Simple = Mr. Simple
            섹시 프리 앤 싱글 = Sexy, Free & Single = Sexy, Free & Single
            마마시타 = MAMACITA = MAMACITA
            데빌 = Devil = Devil
            블랙 수트 = Black Suit = Black Suit
            로시엔토 = Lo Siento = Lo Siento
            슈퍼 클랩 = SUPER Clap = SUPER Clap
            하우스 파티 = House Party = House Party
            돈돈 = Don't Don = Don't Don
            미라클 = Miracle = Miracle

            # D&E 歌曲 / D&E songs
            오빠 오빠 = Oppa, Oppa = Oppa, Oppa
            바웃 유 = 'Bout You = 'Bout You
            비에이디 = B.A.D = B.A.D
            데인저 = Danger = Danger

            # 直播常用词 / Common words
            페이스 체크 = Face Check = Face Check
            에이에이에이 = AAA = AAA
            컴백 = 回归 = comeback
            신곡 = 新歌
            음방 = 打歌节目
            시상식 = 颁奖典礼
            15주년 = 15周年 = 15th anniversary
        """.trimIndent()
    }
}
