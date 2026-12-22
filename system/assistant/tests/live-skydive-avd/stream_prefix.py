"""Preview a syntactically complete prefix of streamed native MDX.

We only synthesize closing tags, never source expressions or application data.
An open tag, string or {...} must finish before any of it becomes visible.
The normal compiler is the final arbiter of all candidates.
"""
from dataclasses import dataclass
import json
from pathlib import Path
import re

_COMPONENTS = json.loads((Path(__file__).parent / 'float-js/components.json').read_text())
_TAGS = frozenset(('View', 'Text', 'Pressable', 'Next', 'Scrub', 'Plot', 'Candles', *_COMPONENTS))
_TAG = re.compile(r'<([A-Z][\w$]*)(?=[\s/>])')
_CLOSE = re.compile(r'</([A-Z][\w$]*)\s*>')
_FUNCTION = re.compile(r'export\s+function\s+([a-zA-Z_$][\w$]*)\s*\(')
_BODY = re.compile(r'\s*\{')
_PAIRS = {'(': ')', '{': '}', '[': ']'}
_QUOTES = ('"', "'", '`')
_REGEX = re.compile(r'/(?:\\.|\[(?:\\.|[^\]\\\n])*\]|[^/\\\[\n])+/[a-z]*')


@dataclass(frozen=True)
class Prefix:
    source: str
    closers: str

    @property
    def document(self):
        return self.source + self.closers


def _balanced(text, i, closer, references):
    """Find the offset after a JS group or tag. Never finish it ourselves.

    JSX in a function or expression stays opaque to the page scanner.
    Track its children separately so apostrophes in text are not JS quotes.
    """
    stack = [closer]
    previous = i - 1
    while i < len(text):
        c = text[i]
        end = stack[-1]
        if end in _QUOTES:
            if c == '\\':
                i += 1
            elif c == end:
                stack.pop()
            elif end == '`' and text.startswith('${', i):
                stack.append('}')
                i += 1
        elif end == '>':
            if c == '>':
                stack.pop()
                if stack and text[i - 1] == '/':
                    stack.pop()  # Self-closing JSX inside JS has no children.
            elif c in ('"', "'"):
                stack.append(c)
            elif c == '{':
                stack.append('}')
            elif c in '<}':
                return None
        elif c == '{':
            stack.append('}')
        elif end.startswith('</') and c != '<':
            pass  # Literal JSX text.
        elif c == '<' and (end.startswith('</') or _value_start(text, previous)):
            if end.startswith('</') and text.startswith(end, i):
                stack.pop()
                i += len(end) - 1
            elif text.startswith('<>', i):
                stack.append('</>')
                i += 1
            else:
                tag = _TAG.match(text, i)
                if not tag:
                    return None
                name = tag.group(1)
                references.add(name)
                stack.extend(('</' + name + '>', '>'))
                i = tag.end() - 1
        elif c == end:
            stack.pop()
        elif c in ')]}':
            return None
        elif c in _PAIRS:
            stack.append(_PAIRS[c])
        elif c in _QUOTES:
            stack.append(c)
        elif text.startswith('//', i):
            i = text.find('\n', i + 2)
            if i < 0:
                return None
            continue
        elif text.startswith('/*', i):
            i = text.find('*/', i + 2)
            if i < 0:
                return None
            i += 2
            continue
        elif c == '/' and _value_start(text, previous):
            regex = _REGEX.match(text, i)
            if not regex:
                return None
            i = regex.end() - 1
        if not c.isspace():
            previous = i
        i += 1
        if not stack:
            return i
    return None


def _value_start(text, previous):
    # Skip trivia when distinguishing JSX and regex from comparison and division.
    return text[previous] in '([{,:?=!&|;' or text.endswith(('return', '=>'), 0, previous + 1)


def _function(text, head, references):
    params = _balanced(text, head.end(), ')', references)
    body = params and _BODY.match(text, params)
    if not body:
        return None
    end = _balanced(text, body.end(), '}', references)
    if end and text.startswith(';', end):
        end += 1
    return end


def project(text):
    """Return the last renderable boundary. Unfinished JS stays opaque."""
    if not text.startswith('export function usePage('):
        return None
    # Declarations are local to this document. Walk them in source order,
    # including helpers inserted between two already renderable View blocks.
    tags = set(_TAGS)
    references = set()
    i = _function(text, _FUNCTION.match(text), references)
    if not i:
        return None
    stack = []
    mark = 0
    shown = False
    while i < len(text):
        c = text[i]
        if c.isspace():
            i += 1
            continue
        if not stack and c == 'e':
            head = _FUNCTION.match(text, i)
            if not head or head.group(1) == 'usePage':
                break
            i = _function(text, head, references)
            if not i:
                break
            tags.add(head.group(1))
            continue
        if c == '<':
            close = _CLOSE.match(text, i)
            if close:
                if not stack or stack[-1][0] != close.group(1):
                    break
                stack.pop()
                # A component may render its own JSX, or Next its label, without children.
                if close.group(1) == 'Next' or close.group(1) not in _TAGS:
                    shown = True
                i = close.end()
            else:
                tag = _TAG.match(text, i)
                if not tag or tag.group(1) not in tags:
                    break
                name = tag.group(1)
                if not stack and name != 'View':
                    break
                i = _balanced(text, tag.end(), '>', references)
                if not i:
                    break
                if text[i - 2] != '/':
                    stack.append((name, i))
                    continue
                shown = True
        elif stack and c == '{':
            i = _balanced(text, i + 1, '}', references)
            if not i:
                break
            shown = True
        elif stack and stack[-1][0] == 'Text':
            # Plain text may grow while its closing tag is still pending.
            while i < len(text) and text[i] not in '<{':
                i += 1
            shown = True
        else:
            break
        if not references <= tags:
            break
        # A Next claims a whole turn. Do not synthesize its closing tag and
        # expose a partially drawn tap target while nested content streams in.
        if any(name in ('Next','Scrub') for name, _ in stack):
            continue
        if shown and (not stack or stack[-1][0] != 'Pressable'):
            mark = i
            pending = stack.copy()
    if not mark:
        return None
    # Only materialize closers for the last renderable boundary. MDX block
    # tags end on their own lines, inline text tags inline.
    newline = text.rfind('\n', 0, mark)
    closing = ''.join(('\n' if at <= newline else '') + '</' + name + '>'
                      for name, at in reversed(pending))
    return Prefix(text[:mark], closing)
