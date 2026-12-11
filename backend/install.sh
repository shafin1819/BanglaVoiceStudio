#!/usr/bin/env bash
# demucs and OpenVoice pin old torch/numpy/gradio versions, so both are installed WITHOUT their
# dependencies (everything they need at runtime is already listed in requirements.txt).
set -e
apt-get -qq install -y ffmpeg git >/dev/null 2>&1 || true
pip install -q -r requirements.txt
pip install -q --no-deps demucs
pip install -q --no-deps git+https://github.com/myshell-ai/OpenVoice.git
