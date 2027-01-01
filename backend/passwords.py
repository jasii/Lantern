"""What a new password must look like.

Only passwords being set or changed are checked; one that already works keeps working. The web forms repeat the simple
parts (`frontend/src/lib/password.ts`) so people hear about them before sending; the common-password check is only here.
"""
from __future__ import annotations

import re
import unicodedata

PASSWORD_MIN = 8
# A shorter name (or part of one) turns up inside ordinary words too often to refuse.
NAME_MIN = 3
# Longer than this is a passphrase, not a common word with something added.
COMMON_CHECK_MAX = 32

# Words behind the most used passwords, in small letters. Digits and symbols around them, and the usual swaps
# (@ for a, 0 for o), are undone before looking here, so "P@ssw0rd2026!" is found as "password".
COMMON = frozenset(
    """
    a aa aaa ab abc abcd abcde abcdef abcdefg abcdefgh abcabc aabbcc
    q qw qwe qwer qwert qwerty qwertyu qwertyui qwertyuiop qwertz azerty qaz qazwsx qazwsxedc wsx zaq zaqwsx
    asd asdf asdfg asdfgh asdfghjkl zxc zxcv zxcvb zxcvbn zxcvbnm qweasd qweasdzxc
    password passwort passwords passwordpassword pass passcode mypassword newpassword yourpassword thepassword pwd
    passphrase changeme changeit changethis letmein letmeinnow opensesame secret topsecret default temp temporary
    welcome welcomehome hello hellohello hellothere hey goodbye login signin logmein user username guest test tester
    testing testtest demo example sample
    admin administrator root superuser master manager system server backup support owner parent parents mommy daddy
    mom dad mama papa mum family myfamily children child kids baby babygirl babyboy
    iloveyou iloveu loveyou loveme lovely love lover forever sweetheart sweetie honey angel princess prince queen king
    sunshine rainbow flower flowers butterfly buttercup summer winter spring autumn fall january february march april
    may june july august september october november december monday tuesday wednesday thursday friday saturday sunday
    dragon monkey tiger lion bear panda puppy kitty kitten cat dog doggy bunny rabbit horse pony unicorn eagle falcon
    phoenix cookie cookies chocolate cheese banana orange apple peanut pepper ginger coffee pizza candy sugar
    football baseball basketball soccer hockey tennis golf cricket rugby chelsea liverpool arsenal barcelona
    yankees cowboys lakers steelers eagles
    superman batman spiderman ironman starwars pokemon pikachu minecraft roblox fortnite naruto matrix hunter ninja
    pirate wizard shadow ghost killer ranger
    michael jordan michelle jennifer jessica ashley daniel thomas robert andrew joshua matthew anthony charlie george
    harry william david james john jack buster maggie bailey harley hannah amanda nicole samantha taylor
    computer internet google facebook youtube samsung iphone android windows microsoft netflix amazon spotify
    whatever nothing trustno trustnoone freedom peace jesus christ blessed heaven faith access mustang ferrari porsche
    mercedes corvette money lucky star stars diamond silver golden
    lantern audiobook audiobooks audiobookshelf storytime story stories bedtime library book books music
    """.split()
)
# Keyboard patterns that only make sense with their digits and symbols.
COMMON_WHOLE = frozenset(
    ("1qaz@wsx", "1qaz!qaz", "!qaz2wsx", "!qaz@wsx", "zaq1@wsx", "zaq!2wsx", "zaq12wsx!", "1qaz2wsx!", "q1w2e3r4!", "1q2w3e4r!", "q1w2e3r4t5!", "1q2w3e4r5t!")
)

_SWAPS = str.maketrans({"@": "a", "4": "a", "8": "b", "3": "e", "6": "g", "9": "g", "!": "i", "1": "i", "|": "l", "0": "o", "$": "s", "5": "s", "7": "t", "+": "t", "2": "z"})


def _is_special(char: str) -> bool:
    """Neither a letter, a number, an accent on a letter nor a space."""
    return not (char.isalnum() or char.isspace() or unicodedata.category(char).startswith("M"))


def _unswapped(text: str) -> set[str]:
    """The word behind the usual swaps; "1" stands for both i and l."""
    return {text, text.translate(_SWAPS), text.replace("1", "l").translate(_SWAPS)}


def is_common(password: str) -> bool:
    """A well-known password, or one with digits and symbols around it."""
    text = password.strip().lower()
    if len(text) > COMMON_CHECK_MAX:
        return False
    if text in COMMON_WHOLE or len(set(text)) <= 3:
        return True
    # How many characters on each side could be decoration.
    before = next((i for i, c in enumerate(text) if c.isalpha()), len(text))
    after = next((i for i, c in enumerate(reversed(text)) if c.isalpha()), len(text))
    return any(
        word in COMMON
        for start in range(before + 1)
        for end in range(len(text) - after, len(text) + 1)
        for word in _unswapped(text[start:end])
    )


def contains_name(password: str, name: str | None) -> bool:
    """The name, or a word of it, is part of the password. Capital letters, spaces and symbols don't hide it."""
    parts = re.findall(r"[^\W_]+", (name or "").casefold())
    folded = "".join(re.findall(r"[^\W_]+", password.casefold()))
    return any(len(part) >= NAME_MIN and part in folded for part in {*parts, "".join(parts)})


def password_problem(password: str | None, *names: str | None, what: str = "Password") -> str | None:
    """Why this can't be a new password, or None when it can. `names`: what the person signs in as."""
    value = password or ""
    missing = [
        text
        for wrong, text in (
            (len(value) < PASSWORD_MIN, f"at least {PASSWORD_MIN} characters"),
            (not any(c.isupper() for c in value), "a capital letter"),
            (not any(c.islower() for c in value), "a lower-case letter"),
            (not any(_is_special(c) for c in value), "a special character such as ! or ?"),
        )
        if wrong
    ]
    if missing:
        return f"{what} needs " + (f"{', '.join(missing[:-1])} and {missing[-1]}" if len(missing) > 1 else missing[0])
    if any(contains_name(value, name) for name in names):
        return f"{what} can't contain the name used to sign in"
    if is_common(value):
        return f"{what} is too common and easy to guess. Try a few unrelated words"
    return None
