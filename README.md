# Visor AX12

**The live image of DJI Goggles 3 on a RadioMaster AX12, over a plain USB cable.**

An ordinary Android app, no root, nothing changed on the radio. It shows the
"Native Video Output" stream of the Visor plugin of the DJI Goggles 3: 1080p,
H.265, about 60 Mbit/s, smooth on the radio's own screen. The radio's HDMI output
mirrors its screen, so the picture goes out there too.

Not affiliated with DJI or RadioMaster. Hobby project, provided as is.

![Live image from the O4 on the radio's screen, under the USB report](docs/live.png)

*Screen of the radio: the live image from the O4, under the app's USB report of
the goggles.*

![The image settings panel](docs/settings.png)

*The settings panel, here over the decoder test.*

## What is in it

The radio runs Android 9 and its kernel has no driver for the network card the
goggles present over USB. So everything is done inside the app:

- **A USB network card in user space.** The app opens the two RNDIS interfaces of
  the goggles through the Android USB host API and exchanges Ethernet frames
  itself.
- **A small TCP client written in Kotlin.** Receive only: ARP, handshake and
  acknowledgements. Just enough to connect to the stream port.
- **A start without a key frame.** The stream never sends one. The app feeds the
  hardware decoder a fabricated grey key frame, then hides the picture until the
  stream has refreshed the whole image.
- **Low latency display.** Hardware HEVC decoder; only the latest decoded frame
  is shown, the rest is dropped.
- **Image settings on the GPU**, with a small settings panel: lens correction
  (defish) for the O4 camera, mid detail, saturation, contrast, and an optional
  temporal denoise.

Measured on the radio with the goggles and an O4 air unit: 1920x1080, about
60 Mbit/s in, 48 to 53 frames per second on screen with the settings on, decoder
queue empty, processor around 48 °C.

## Wiring that works

- Radio: **host mode enabled** in its settings, effective after a reboot.
- A **USB-A to USB-C adapter on the radio side**, then a USB-A to USB-C cable to
  the goggles.
- Goggles: Visor running, **without** OTG mode.

The radio then sees the goggles as `2ca3:0020` (RNDIS network card, storage, and
five vendor interfaces). Without host mode the radio has no USB host bus: it
powers the goggles but does not see them.

## What the app touches, and what it does not

- It claims only the two network interfaces of the goggles (RNDIS control and
  data). Never the vendor interfaces, never the storage.
- It only receives. What it sends is what a network client must send: the RNDIS
  opening messages, ARP, and TCP acknowledgements.
- Nothing is modified on the radio.

## Known limits

- H.265 only.
- The stream shows about 50 frames per second on screen rather than 60, with
  small jumps in frame numbering every few seconds. Not understood yet.
- The denoise is not great.
- Delay against other receivers has not been measured.
- Not tested with the aircraft armed: the effect on the radio's control link has
  not been checked. **Do not rely on it in flight.**

## Build

Needs JDK 17 and the Android SDK.

    ./gradlew testDebugUnitTest assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

The unit tests run on the computer, without the radio.

Code comments are in French.

## License

MIT. See `LICENSE`.
