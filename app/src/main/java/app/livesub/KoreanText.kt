package app.livesub

/**
 * SenseVoice 识别韩语时，常把一个词拆成几段、中间多出空格（“그 는 괜 찮은 척 하 려고”）。
 * 这里按两条简单规则把明显拆错的地方合回去：
 * 1. 单独一个音节、又不是常见的独立单字词（수、것、큰、잘……）或助词 → 和右边的词连起来；
 * 2. 单独的助词或词尾（을、는、면、에서……）→ 贴到左边的词上。
 * 规则不懂语法，个别地方会合错或没合上，但比原样好读得多。
 */
object KoreanText {
    /** 常单独出现在词尾、本该贴着前一个词的音节。不含“이”：它也常作“这”单独出现。 */
    private val SUFFIXES = setOf(
        "을", "를", "가", "은", "는", "의", "에", "도", "만", "와", "과", "로", "고", "면", "지",
        "서", "요", "다", "게", "데", "니", "죠", "야", "까", "며", "랑", "께", "든", "네", "냐",
    )

    /** 两个字的助词：同样贴到左边的词上（“지하철 에서”→“지하철에서”）。 */
    private val PARTICLES = setOf(
        "에서", "에게", "한테", "부터", "까지", "처럼", "으로", "이랑", "이나", "마다", "밖에", "조차", "께서",
    )

    /** 常作独立单字词的音节：不往右合。 */
    private val STANDALONE = setOf(
        "수", "것", "거", "큰", "중", "줄", "할", "해", "한", "될", "볼", "갈", "올", "뭐", "왜",
        "더", "잘", "안", "못", "또", "다", "좀", "꼭", "막", "참", "딱", "제", "내", "네", "너",
        "나", "저", "그", "이", "두", "세", "몇", "일", "때", "데", "듯", "게", "건", "걸",
        "난", "넌", "날", "널", "뭘", "자", "예", "응", "음",
    )

    private fun isHangul(c: Char) = c in '가'..'힣'

    private fun isSyllable(word: String) = word.length == 1 && isHangul(word[0])

    /** 去掉韩语里多出来的空格。不含韩文的文字原样返回。 */
    fun fixSpacing(text: String): String {
        if (text.none { isHangul(it) }) return text
        var words = text.trim().split(SPACES).filter { it.isNotEmpty() }
        if (words.size < 2) return text.trim()
        // 1. 单独的音节（不是常见单字词）往右粘：从右往左处理，“척 하 려고”→“척하려고”
        val glued = ArrayList<String>()
        for (w in words.asReversed()) {
            val next = glued.lastOrNull()
            if (next != null && isSyllable(w) && w !in STANDALONE && w !in SUFFIXES && isHangul(next.first())) {
                glued[glued.size - 1] = w + next
            } else {
                glued.add(w)
            }
        }
        words = glued.asReversed()
        // 2. 单独的助词、词尾往左粘：“그 는”→“그는”
        val out = ArrayList<String>()
        for (w in words) {
            val prev = out.lastOrNull()
            val head = w.takeWhile { isHangul(it) }
            if (prev != null && isHangul(prev.last()) && ((isSyllable(head) && head in SUFFIXES) || head in PARTICLES)) {
                out[out.size - 1] = prev + w
            } else {
                out.add(w)
            }
        }
        return out.joinToString(" ")
    }

    /** 去掉汉字和中日文标点（韩语直播的识别结果里出现这些，基本是把背景声误认成了中日文）。 */
    fun dropHan(text: String): String =
        text.replace(HAN, "").replace(MULTI_SPACE, " ").trim()

    /**
     * 像不像唱歌、背景声被误认出来的零碎文字：一段声音很长，认出来的字却很少。
     * 正常说话每秒有 4–7 个字；“려.”“글글.”这类每秒不到 1 个字。短的一段（2.5 秒以内）不判断，
     * 免得误伤“응.”“안녕.”这类短回应。完全没有字（只有标点）的一律算。
     */
    fun looksLikeNoise(text: String, seconds: Double): Boolean {
        val letters = text.count { it.isLetterOrDigit() }
        if (letters == 0) return true
        return seconds >= 2.5 && letters / seconds < 0.8
    }

    /** 去掉日文假名（视频语言是韩语时，背景里的日语歌词、人声会被识别出来混进原文）。 */
    fun dropKana(text: String): String =
        text.replace(KANA, "").replace(MULTI_SPACE, " ").trim()

    // 每 0.5 秒都要用：编译一次
    private val SPACES = Regex(" +")
    private val MULTI_SPACE = Regex(" {2,}")
    private val HAN = Regex("[\\u4E00-\\u9FFF\\u3000-\\u303F]+")
    private val KANA = Regex("[\\u4E00-\\u9FFF]*[\\u3040-\\u30FF\\u31F0-\\u31FF\\uFF66-\\uFF9F]+[\\u3000-\\u303F\\u4E00-\\u9FFF、。！？]*")
}
