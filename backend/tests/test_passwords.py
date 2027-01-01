"""The rule for new passwords: long enough, mixed characters, not the person's name, not a well-known one."""
import pytest

from backend.passwords import password_problem


@pytest.mark.parametrize("password", ["Quiet-harbour", "correct Horse, battery", "Tr0ub4dor&3xyz", "Élan-vital", "Dragonfly?", "Zx9!kQ2v"])
def test_good_passwords(password):
    assert password_problem(password, "Emma") is None


def test_everything_missing_is_named_at_once():
    assert password_problem("abc", "Emma") == (
        "Password needs at least 8 characters, a capital letter and a special character such as ! or ?"
    )
    assert password_problem(None) == (
        "Password needs at least 8 characters, a capital letter, a lower-case letter and a special character such as ! or ?"
    )
    assert password_problem("QUIET-HARBOUR") == "Password needs a lower-case letter"
    assert password_problem("QuietHarbour7", what="App password") == "App password needs a special character such as ! or ?"


@pytest.mark.parametrize("password", ["Quiet Harbour", "QuietHarbo\u0301ur", "QuietHarbour "])
def test_spaces_and_accents_are_not_special_characters(password):
    assert "special character" in password_problem(password)


@pytest.mark.parametrize(
    "password",
    ["Password1!", "P@ssw0rd2026!", "!!Welcome!!", "Qwerty123!", "Letmein!1", "Iloveyou!", "Passw0rd!", "1L0vey0u!!",
     "Summer2026!", "Aaaaaaa1!", "1qaz@WSX", "Lantern1!", "Welc0me!!", "$uperMan!", "Abcd1234!", "12345678Aa!"],
)
def test_well_known_passwords_are_refused(password):
    assert "too common" in password_problem(password, "Emma")


def test_a_passphrase_with_a_common_word_is_fine():
    assert password_problem("Password-of-the-owls") is None
    assert password_problem("Monkey+teapot") is None


@pytest.mark.parametrize(
    ("password", "name"),
    [("Hi-eMMa-77", "Emma"), ("Em-ma-Quiet", "emma"), ("Quiet-smith", "Emma Smith"), ("X!EmmaSmith", "Emma Smith"), ("Élodie-77", "élodie")],
)
def test_the_name_is_refused_however_it_is_written(password, name):
    assert "name used to sign in" in password_problem(password, name)


def test_short_names_are_part_of_ordinary_words():
    assert password_problem("Quiet-boats", "Bo") is None
    assert password_problem("Quiet-harbour", None, "") is None


def test_a_very_long_password_is_checked_quickly():
    assert password_problem("Aa!" + "!1" * 5000) is None
