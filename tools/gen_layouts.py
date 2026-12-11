#!/usr/bin/env python3
"""Generate android/app/src/main/assets/layouts.json.

Source of truth for keyboard layouts. Each layout lists, per physical key
(USB HID usage), the character produced with no modifier, with Shift and
with AltGr. Dead keys are marked with a trailing '~dead' and are typed as
dead key + space to get the bare character.

Output: {"layouts":[{"id","name","map":{char: [[mod,key],...]}}]}
"""
import json, os, sys

SHIFT, ALTGR, ALT = 0x02, 0x40, 0x04
ENTER, TAB, SPACE = 0x28, 0x2B, 0x2C
KP = {str(d): (0x62 if d == 0 else 0x58 + d) for d in range(10)}  # keypad 0-9

LETTERS = {c: 0x04 + i for i, c in enumerate("abcdefghijklmnopqrstuvwxyz")}


def qwerty_letters(t):
    for c, u in LETTERS.items():
        t[u] = [c, c.upper(), None]


# ---------------- US ----------------
def us():
    t = {}
    qwerty_letters(t)
    rows = {
        0x35: "`~", 0x1E: "1!", 0x1F: "2@", 0x20: "3#", 0x21: "4$", 0x22: "5%",
        0x23: "6^", 0x24: "7&", 0x25: "8*", 0x26: "9(", 0x27: "0)", 0x2D: "-_",
        0x2E: "=+", 0x2F: "[{", 0x30: "]}", 0x31: "\\|", 0x33: ";:", 0x34: "'\"",
        0x36: ",<", 0x37: ".>", 0x38: "/?",
    }
    for u, s in rows.items():
        t[u] = [s[0], s[1], None]
    return t


# ---------------- UK ----------------
def uk():
    t = us()
    t[0x35] = ["`", "¬", "¦"]
    t[0x1F] = ["2", '"', None]
    t[0x20] = ["3", "£", None]
    t[0x21] = ["4", "$", "€"]
    t[0x34] = ["'", "@", None]
    t[0x31] = None  # ISO keyboard: use non-US keys below
    t[0x32] = ["#", "~", None]
    t[0x64] = ["\\", "|", None]
    t[LETTERS["e"]] = ["e", "E", "é"]
    return t


# ---------------- French AZERTY (Windows) ----------------
def fr():
    t = {}
    azerty = {  # physical (qwerty) letter key -> azerty letter
        "q": "a", "w": "z", "a": "q", "z": "w", "m": None,
    }
    for c, u in LETTERS.items():
        out = azerty.get(c, c)
        if out is not None:
            t[u] = [out, out.upper(), None]
    t[0x33] = ["m", "M", None]           # ; key -> m
    t[0x10] = [",", "?", None]           # qwerty M key -> ,
    t[LETTERS["e"]] = ["e", "E", "€"]
    t[0x35] = ["²", None, None]
    t[0x1E] = ["&", "1", None]
    t[0x1F] = ["é", "2", "~~dead"]
    t[0x20] = ['"', "3", "#"]
    t[0x21] = ["'", "4", "{"]
    t[0x22] = ["(", "5", "["]
    t[0x23] = ["-", "6", "|"]
    t[0x24] = ["è", "7", "`~dead"]
    t[0x25] = ["_", "8", "\\"]
    t[0x26] = ["ç", "9", "^"]
    t[0x27] = ["à", "0", "@"]
    t[0x2D] = [")", "°", "]"]
    t[0x2E] = ["=", "+", "}"]
    t[0x2F] = ["^~dead", "¨~dead", None]
    t[0x30] = ["$", "£", "¤"]
    t[0x34] = ["ù", "%", None]
    t[0x31] = ["*", "µ", None]
    t[0x36] = [";", ".", None]
    t[0x37] = [":", "/", None]
    t[0x38] = ["!", "§", None]
    t[0x64] = ["<", ">", None]
    return t


# ---------------- Italian (Windows) ----------------
def it():
    t = {}
    qwerty_letters(t)
    t[LETTERS["e"]] = ["e", "E", "€"]
    rows = {
        0x35: ["\\", "|", None],
        0x1E: ["1", "!", None], 0x1F: ["2", '"', None], 0x20: ["3", "£", None],
        0x21: ["4", "$", None], 0x22: ["5", "%", None], 0x23: ["6", "&", None],
        0x24: ["7", "/", None], 0x25: ["8", "(", None], 0x26: ["9", ")", None],
        0x27: ["0", "=", None], 0x2D: ["'", "?", None], 0x2E: ["ì", "^", None],
        0x2F: ["è", "é", "["], 0x30: ["+", "*", "]"],
        0x33: ["ò", "ç", "@"], 0x34: ["à", "°", "#"], 0x31: ["ù", "§", None],
        0x36: [",", ";", None], 0x37: [".", ":", None], 0x38: ["-", "_", None],
        0x64: ["<", ">", None],
    }
    t.update(rows)
    return t


# Shift+AltGr combos that the table format above can't express
EXTRA = {
    "it": {"{": [[SHIFT | ALTGR, 0x2F]], "}": [[SHIFT | ALTGR, 0x30]]},
}

# Characters with no key on a layout: typed with Alt + numpad code (NumLock on)
ALTCODES = {"~": "0126", "`": "0096", "{": "0123", "}": "0125", "|": "0124"}


def build(lid, name, table):
    m = {}
    dead_space = {}
    for u, entry in table.items():
        if not entry:
            continue
        for mod, ch in zip((0, SHIFT, ALTGR), entry):
            if not ch:
                continue
            if ch.endswith("~dead"):
                base = ch[:-5]
                # dead key followed by space gives the bare character
                dead_space[base] = [[mod, u], [0, SPACE]]
                continue
            m.setdefault(ch, [[mod, u]])
    for ch, seq in dead_space.items():
        m.setdefault(ch, seq)
    for ch, seq in EXTRA.get(lid, {}).items():
        m.setdefault(ch, seq)
    for ch, code in ALTCODES.items():
        m.setdefault(ch, [[ALT, KP[d]] for d in code])
    m["\n"] = [[0, ENTER]]
    m["\t"] = [[0, TAB]]
    m[" "] = [[0, SPACE]]
    return {"id": lid, "name": name, "map": m}


LAYOUTS = [
    build("us", "English (US)", us()),
    build("uk", "English (UK)", uk()),
    build("fr", "French (AZERTY)", fr()),
    build("it", "Italian", it()),
]

if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(__file__), "..", "android", "app", "src", "main", "assets", "layouts.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as f:
        json.dump({"version": 1, "layouts": LAYOUTS}, f, ensure_ascii=False, indent=1)
    print("wrote", out)
