"""Post-ASR replacement rules, tried offline before they go into the app.

Two kinds of error need two different mechanisms:

1. Word confusions (신곡 heard as 신고). 신고 is an everyday word (report /
   declaration), so a rule only fires next to a collocation that makes the
   intended word clear, e.g. "신고를 공개".
2. Latin acronyms read out as Korean letter names (AAA -> 에이에이에이). Rules
   are generated from the term list only: each Latin term's letter-name
   sequence is replaced by the term. There is deliberately no general
   Korean-to-Latin decoder: 이, 오, 비 ... are ordinary Korean words.

apply(text, terms) returns (new_text, [(rule_id, before, after, context)]).
"""
import re

# ---- 1. collocation rules (generic K-pop vocabulary, no private terms) ----

# A batchim-final noun needs 을/이/은/과 where the misheard vowel-final one had 를/가/는/와.
PARTICLE_FIX = {"를": "을", "가": "이", "는": "은", "와": "과", "": ""}
NOT_HANGUL_BEFORE = r"(?<![가-힣])"
COLLOC = r"(?=[^.?!。\n]{0,12}(?:공개|발표|음원|타이틀|무대|뮤비|뮤직비디오|컴백|활동|티저))"

RULES = [
    ("sin-gok",
     re.compile(NOT_HANGUL_BEFORE + r"신고(를|가|는|와|)" + COLLOC),
     lambda m: "신곡" + PARTICLE_FIX[m[1]]),
]

# ---- 2. acronym rules generated from the term list ----

LETTER = {
    "A": "에이", "B": "비", "C": "씨", "D": "디", "E": "이", "F": "에프", "G": "지", "H": "에이치",
    "I": "아이", "J": "제이", "K": "케이", "L": "엘", "M": "엠", "N": "엔", "O": "오", "P": "피",
    "Q": "큐", "R": "알", "S": "에스", "T": "티", "U": "유", "V": "브이", "W": "더블유", "X": "엑스",
    "Y": "와이", "Z": "제트",
}


def acronym_rules(terms):
    """Only all-caps Latin terms of 2–6 letters. The last letter name may lose
    its final syllable (에이에이에 + 에서 is how the recogniser merged
    'AAA에서'), but every other letter must be complete."""
    out = []
    for t in terms:
        if not re.fullmatch(r"[A-Z]{2,6}", t):
            continue
        names = [LETTER[c] for c in t]
        last = names[-1]
        last_pat = re.escape(last) if len(last) == 1 else re.escape(last[:-1]) + "(?:" + re.escape(last[-1]) + ")?"
        pat = r"\s*".join(re.escape(n) for n in names[:-1]) + r"\s*" + last_pat
        # Do not fire inside a longer run of letter names.
        out.append((f"acr-{t}", re.compile(NOT_HANGUL_BEFORE + pat), lambda m, t=t: t))
    return out


def apply(text, terms=()):
    log = []
    for rule_id, pat, repl in RULES + acronym_rules(terms):
        def sub(m, rule_id=rule_id, repl=repl):
            new = repl(m)
            ctx = text[max(0, m.start() - 20):m.end() + 20]
            log.append((rule_id, m[0], new, ctx))
            return new
        text = pat.sub(sub, text)
    return text, log
