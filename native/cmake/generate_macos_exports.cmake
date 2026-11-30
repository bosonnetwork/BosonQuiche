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

# Generate the macOS exported-symbols list from the C JNI sources at build time.
file(GLOB boson_jni_sources "${SOURCE_DIR}/*.c" "${SOURCE_DIR}/*.inc")
set(boson_exports "_JNI_OnLoad" "_JNI_OnUnload")
foreach(source IN LISTS boson_jni_sources)
    file(READ "${source}" boson_text)
    string(REGEX MATCHALL "JNICALL JN\\([A-Za-z0-9_]+\\)" boson_names "${boson_text}")
    foreach(name IN LISTS boson_names)
        string(REGEX REPLACE "^JNICALL JN\\(([A-Za-z0-9_]+)\\)$" "\\1" boson_method "${name}")
        list(APPEND boson_exports "_Java_io_bosonnetwork_quiche_Native_${boson_method}")
    endforeach()
endforeach()
list(REMOVE_DUPLICATES boson_exports)
list(SORT boson_exports)
set(boson_exports_text "")
foreach(export IN LISTS boson_exports)
    string(APPEND boson_exports_text "${export}\n")
endforeach()
set(boson_existing "")
if(EXISTS "${OUTPUT}")
    file(READ "${OUTPUT}" boson_existing)
endif()
if(NOT boson_existing STREQUAL boson_exports_text)
    file(WRITE "${OUTPUT}" "${boson_exports_text}")
endif()
