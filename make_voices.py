import os
from gtts import gTTS

clips = {
    "closer": "Come closer",
    "back": "Move back",
    "left": "Move to your left",
    "right": "Move to your right",
    "up": "Move the camera up",
    "down": "Move the camera down",
    "level": "Straighten the phone",
    "head": "Keep your head straight",
    "face": "Face the camera",
    "unseen": "I can not see you",
    "perfect": "Perfect. Hold still",
}
os.makedirs("app/src/main/res/raw", exist_ok=True)
for name, text in clips.items():
    gTTS(text, lang="en").save(f"app/src/main/res/raw/{name}.mp3")
