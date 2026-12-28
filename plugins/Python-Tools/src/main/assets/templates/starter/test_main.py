"""Tests for main.py. Tap Run tests to run them."""

from main import greet


def test_greet():
    assert greet("Ada") == "Hello, Ada!"
