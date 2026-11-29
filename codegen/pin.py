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

"""Tie the phase 0 inputs to the upstream pin in native/quiche.json."""

import hashlib
import json
from pathlib import Path

CODEGEN = Path(__file__).resolve().parent
ROOT = CODEGEN.parent
PIN = ROOT / 'native/quiche.json'
HEADER = CODEGEN / 'quiche.h'
DOCS = CODEGEN / 'api-docs.json'


def upstream():
    """Read the pin that the build and the generators share."""
    return json.loads(PIN.read_text())


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def verify_header():
    """Fail unless the vendored header is the one named by the pin."""
    pinned = upstream()
    digest = hashlib.sha256(HEADER.read_bytes()).hexdigest()
    require(digest == pinned['header_sha256'],
            'codegen/quiche.h differs from native/quiche.json header_sha256')
    return pinned


def verify_docs(snapshot):
    """Fail unless a documentation snapshot belongs to the pinned tag."""
    tag = upstream()['tag']
    require(snapshot.get('version') == tag,
            'api-docs.json documents ' + str(snapshot.get('version'))
            + ', but native/quiche.json pins ' + tag)
    return snapshot
