# Bangla Voice Studio

1. **Backend (Google Colab, GPU runtime)**: open `backend/colab_notebook.ipynb` in Colab and run the 3 cells
   (upload `colab_server.py` + `requirements.txt` when asked). A public `trycloudflare.com` URL is printed.
2. **Android app**: push this folder to a GitHub repo (branch `main`). The workflow in `.github/workflows/build.yml`
   builds `app-debug.apk` and uploads it as an artifact (Actions tab).
3. Open the app, paste the URL in the top bar, tap **Connect**.

Voice engine: `facebook/mms-tts-ben` speaks native Bengali, then OpenVoice V2 swaps in your saved voice's timbre
(timbre only - emotion tags are approximated with rate/pitch/gain). First TTS call downloads the models.

Local build: `cd android_app && gradle wrapper --gradle-version 8.7 && ./gradlew assembleDebug`
