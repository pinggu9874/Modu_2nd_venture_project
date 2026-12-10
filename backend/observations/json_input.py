"""Bounded, unambiguous JSON and lossless text validation at input boundaries.

Do not normalize, repair, log, or echo invalid source text. This is not a
receipt migration: an older unconfirmed command must remain unchanged.
"""
import json
import math

MAX_JSON_BYTES = 32768
MAX_JSON_DEPTH = 64


class InvalidJSONInput(ValueError):
    pass


class InvalidJSONText(InvalidJSONInput):
    """A decoded string cannot be stored; preserve the existing invalid_text code."""
    pass


def valid_text(value):
    if not isinstance(value, str) or '\x00' in value:
        return False
    try:
        value.encode('utf-8', errors='strict')
    except UnicodeError:
        return False
    return True


def decode_json(raw, encoding='utf-8', *, max_bytes=MAX_JSON_BYTES):
    """Accept UTF-8 JSON only, preserving all valid keys and values exactly."""
    if not isinstance(raw, bytes) or len(raw) > max_bytes:
        raise InvalidJSONInput('Invalid JSON input')
    if (encoding or 'utf-8').lower().replace('_', '-') not in ('utf-8', 'utf8'):
        raise InvalidJSONInput('Invalid JSON input')

    def unique_object(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise InvalidJSONInput('Invalid JSON input')
            result[key] = value
        return result

    def constant(_):
        raise InvalidJSONInput('Invalid JSON input')

    try:
        parsed = json.loads(raw.decode('utf-8', errors='strict'),
                            object_pairs_hook=unique_object, parse_constant=constant)
        stack = [(parsed, 0)]
        while stack:
            value, depth = stack.pop()
            if depth > MAX_JSON_DEPTH:
                raise InvalidJSONInput('Invalid JSON input')
            if isinstance(value, dict):
                if any(not valid_text(key) for key in value):
                    raise InvalidJSONText('Invalid JSON input')
                stack.extend((v, depth + 1) for v in value.values())
            elif isinstance(value, list):
                stack.extend((v, depth + 1) for v in value)
            elif isinstance(value, str) and not valid_text(value):
                raise InvalidJSONText('Invalid JSON input')
            elif isinstance(value, float) and not math.isfinite(value):
                raise InvalidJSONInput('Invalid JSON input')
    except InvalidJSONInput:
        raise
    except (ValueError, UnicodeError, RecursionError):
        # Never return decoder excerpts, submitted keys, credentials, or text.
        raise InvalidJSONInput('Invalid JSON input') from None
    return parsed
