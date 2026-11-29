#!/usr/bin/env python3

# Copyright (c) 2026 bosonnetwork.io
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.

"""Render the repository LICENSE as the block prepended to generated source."""

from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LICENSE = ROOT / 'LICENSE'


def header(path=LICENSE):
    """Return the licence as a C-style comment that C, Java and Rust accept.

    The repository `LICENSE` stays the single legal text; the first two lines
    (the "MIT License" title and the blank line after it) are not part of it.
    """
    body = Path(path).read_text().splitlines()[2:]
    lines = [' * ' + line if line else ' *' for line in body]
    return '/*\n' + '\n'.join(lines) + '\n */\n'


if __name__ == '__main__':
    print(header(), end='')
