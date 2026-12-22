#!/usr/bin/env python3
"""
AnLix Interactive Kernel Runner Daemon
Provides persistent, stateful code execution for Code IDE extensions (e.g. Jupyter Notebook).
Reads JSON lines from stdin, executes in persistent namespace, captures stdout/stderr, HTML representations and plots.
"""

import os

# Must be set before matplotlib is ever imported; switching backend after
# pyplot loads is too late and can fail or open a GUI backend.
os.environ.setdefault('MPLBACKEND', 'Agg')

import sys
import io
import json
import base64
import builtins
import traceback
import ast
import warnings
from html.parser import HTMLParser

user_ns = {
    '__name__': '__main__',
    '__doc__': None,
    '__package__': None
}

class BlockedStdin(io.StringIO):
    """Prevents user code from hanging the kernel runner daemon if input() is invoked."""
    def _blocked(self, *args, **kwargs):
        raise RuntimeError("Interactive input() is not supported in notebook cells.")
    read = _blocked
    readline = _blocked
    readlines = _blocked
    __next__ = _blocked
    def __iter__(self):
        return self

def _blocked_input(prompt=''):
    raise RuntimeError("Interactive input() is not supported in notebook cells.")

# --- HTML sanitizer for _repr_html_ output ---------------------------------
# Notebook HTML is inserted into the IDE WebView, which also hosts the
# extension bridge, so scripts/event handlers must never survive.
_ALLOWED_TAGS = {
    'a', 'abbr', 'b', 'blockquote', 'br', 'caption', 'code', 'dd', 'div',
    'dl', 'dt', 'em', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'i', 'img',
    'li', 'ol', 'p', 'pre', 'small', 'span', 'strong', 'sub', 'sup',
    'table', 'tbody', 'td', 'tfoot', 'th', 'thead', 'tr', 'u', 'ul',
}
_ALLOWED_ATTRS = {
    'class', 'id', 'title', 'colspan', 'rowspan', 'align', 'valign',
    'width', 'height', 'border', 'cellpadding', 'cellspacing',
}
_DROP_CONTENT_TAGS = {'script', 'style', 'iframe', 'object', 'embed', 'form', 'noscript'}

class _HtmlSanitizer(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.parts = []
        self._drop_depth = 0

    def _safe_attrs(self, tag, attrs):
        out = []
        for name, value in attrs:
            name = name.lower()
            value = value or ''
            if name.startswith('on') or name == 'style':
                continue
            if tag == 'a' and name == 'href':
                if value.strip().lower().startswith(('http://', 'https://', 'mailto:', '#')):
                    out.append((name, value))
                continue
            if tag == 'img' and name in ('src', 'alt'):
                if name == 'src' and not value.strip().lower().startswith(
                        ('data:image/', 'http://', 'https://')):
                    continue
                out.append((name, value))
                continue
            if name in _ALLOWED_ATTRS:
                out.append((name, value))
        return out

    @staticmethod
    def _escape_attr(value):
        return (value.replace('&', '&amp;').replace('"', '&quot;')
                     .replace('<', '&lt;').replace('>', '&gt;'))

    @staticmethod
    def _escape_text(value):
        return (value.replace('&', '&amp;')
                     .replace('<', '&lt;').replace('>', '&gt;'))

    def handle_starttag(self, tag, attrs):
        tag = tag.lower()
        if tag in _DROP_CONTENT_TAGS:
            self._drop_depth += 1
            return
        if self._drop_depth or tag not in _ALLOWED_TAGS:
            return
        rendered = ''.join(
            ' %s="%s"' % (name, self._escape_attr(value))
            for name, value in self._safe_attrs(tag, attrs))
        self.parts.append('<%s%s>' % (tag, rendered))

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)
        if tag.lower() in _DROP_CONTENT_TAGS:
            self._drop_depth = max(0, self._drop_depth - 1)

    def handle_endtag(self, tag):
        tag = tag.lower()
        if tag in _DROP_CONTENT_TAGS:
            self._drop_depth = max(0, self._drop_depth - 1)
            return
        if self._drop_depth or tag not in _ALLOWED_TAGS:
            return
        self.parts.append('</%s>' % tag)

    def handle_data(self, data):
        if not self._drop_depth:
            self.parts.append(self._escape_text(data))

def sanitize_html(html_text):
    try:
        parser = _HtmlSanitizer()
        parser.feed(html_text)
        parser.close()
        return ''.join(parser.parts)
    except Exception:
        return None

def capture_matplotlib_plots():
    """Returns every open figure as base64 PNG, not just the last one."""
    images = []
    try:
        if 'matplotlib' in sys.modules:
            import matplotlib.pyplot as plt
            for num in plt.get_fignums():
                try:
                    fig = plt.figure(num)
                    buf = io.BytesIO()
                    fig.savefig(buf, format='png', bbox_inches='tight', dpi=120)
                    images.append(base64.b64encode(buf.getvalue()).decode('utf-8'))
                except Exception:
                    pass
            plt.close('all')
    except Exception:
        pass
    return images

def execute_code(code_str):
    stdout_capture = io.StringIO()
    stderr_capture = io.StringIO()
    old_stdout = sys.stdout
    old_stderr = sys.stderr
    old_stdin = sys.stdin
    old_input = builtins.input
    sys.stdout = stdout_capture
    sys.stderr = stderr_capture
    sys.stdin = BlockedStdin()
    builtins.input = _blocked_input
    error_text = None
    captured_html = None

    try:
        if 'matplotlib' in sys.modules:
            warnings.filterwarnings('ignore', category=UserWarning, module='matplotlib')

        # Configure pandas display formatting to avoid wrapping on wide outputs
        if 'pandas' in sys.modules:
            try:
                import pandas as _pd
                _pd.set_option('display.width', 1000)
                _pd.set_option('display.max_columns', 50)
            except Exception:
                pass

        tree = ast.parse(code_str, filename='<notebook-cell>', mode='exec')
        if tree.body and isinstance(tree.body[-1], ast.Expr):
            last_expr = tree.body.pop()
            if tree.body:
                exec(compile(tree, '<notebook-cell>', 'exec'), user_ns)
            eval_res = eval(compile(ast.Expression(last_expr.value), '<notebook-cell>', 'eval'), user_ns)
            if eval_res is not None:
                html_repr = None
                if hasattr(eval_res, '_repr_html_') and callable(getattr(eval_res, '_repr_html_')):
                    try:
                        html_repr = eval_res._repr_html_()
                    except Exception:
                        html_repr = None
                elif hasattr(eval_res, 'to_html') and callable(getattr(eval_res, 'to_html')):
                    try:
                        html_repr = eval_res.to_html()
                    except Exception:
                        html_repr = None

                if html_repr and isinstance(html_repr, str):
                    captured_html = sanitize_html(html_repr)
                    if captured_html is None:
                        print(repr(eval_res))
                else:
                    print(repr(eval_res))
        else:
            exec(compile(tree, '<notebook-cell>', 'exec'), user_ns)
    except (SystemExit, KeyboardInterrupt):
        # exit()/quit() in a cell must not kill the kernel daemon.
        error_text = traceback.format_exc()
    except Exception:
        error_text = traceback.format_exc()
    finally:
        sys.stdout = old_stdout
        sys.stderr = old_stderr
        sys.stdin = old_stdin
        builtins.input = old_input

    images = capture_matplotlib_plots()

    res = {
        'status': 'error' if error_text else 'ok',
        'stdout': stdout_capture.getvalue(),
        'stderr': stderr_capture.getvalue(),
        'error': error_text,
        # `image` kept for older extensions; `images` carries every figure.
        'image': images[0] if images else None,
        'images': images
    }
    if captured_html:
        res['html'] = captured_html
    return res

def main():
    ready_msg = json.dumps({'event': 'ready', 'pid': os.getpid()})
    sys.stdout.write(ready_msg + '\n')
    sys.stdout.flush()

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        req_id = ''
        try:
            req = json.loads(line)
            action = req.get('action', 'execute')
            req_id = req.get('id', '')

            if action == 'execute':
                code = req.get('code', '')
                res = execute_code(code)
                res['id'] = req_id
                res['event'] = 'result'
                sys.stdout.write(json.dumps(res) + '\n')
                sys.stdout.flush()
            elif action == 'restart':
                user_ns.clear()
                user_ns.update({'__name__': '__main__', '__doc__': None, '__package__': None})
                sys.stdout.write(json.dumps({'id': req_id, 'event': 'restarted', 'status': 'ok'}) + '\n')
                sys.stdout.flush()
            elif action == 'ping':
                sys.stdout.write(json.dumps({'id': req_id, 'event': 'pong'}) + '\n')
                sys.stdout.flush()
            elif action == 'exit':
                break
            else:
                sys.stdout.write(json.dumps({
                    'id': req_id,
                    'status': 'error',
                    'error': 'Unknown action: %s' % action,
                }) + '\n')
                sys.stdout.flush()
        except (SystemExit, KeyboardInterrupt):
            raise
        except Exception as e:
            # Always carry the request id so the host callback can complete.
            sys.stdout.write(json.dumps({
                'id': req_id,
                'error': str(e),
                'status': 'fatal',
            }) + '\n')
            sys.stdout.flush()

if __name__ == '__main__':
    main()
