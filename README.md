# Logger: sensor-based context detection for notifications

An Android research prototype that works out what situation the phone is in from its own sensors,
and sets the ringer to match:

| Context | Meaning | Ringer |
|---|---|---|
| `pocket` | phone in a pocket | Vibrate |
| `table` | phone lying face-up on a table | Ring |
| `hand_active` | phone in the hand, being used | Silent (you are already looking at it) |
| `hand_idle` | phone held but not in use | Vibrate |

The guiding principle: use the quietest channel that will still reach the user. Everything runs on
the device. No camera, microphone or network is used, and no sensor data leaves the phone.

The app has three tabs:

- **Logger**: records labelled sensor data for training and analysis.
- **Live context**: shows the recognised context live and changes the ringer.
- **Chat**: sends a simulated incoming message, so you can hear and feel the ringer behaviour.

## Requirements

- An Android phone running **Android 9 (API 28) or newer**, with an accelerometer. A gyroscope and
  light sensor are needed for good recognition. Developed and tested on a Samsung Galaxy S22
  (Android 16).
- To build: **Android Studio** (recent version) with the Android SDK, or a JDK plus the included
  Gradle wrapper.

## Install

1. On the phone, enable **Developer options → USB debugging**, and connect it to your computer by USB.
2. Either:
   - open the project in Android Studio and press **Run**, or
   - from the project root run:
     ```
     ./gradlew installDebug        # macOS / Linux
     gradlew.bat installDebug      # Windows
     ```
3. The app appears on the phone as **Logger**.

## Permissions

The app asks for these when it first needs them:

| Permission | Why | How to grant |
|---|---|---|
| Notifications | Shows the ongoing "recording" / "demo running" notification and the simulated chat message | Accept the system prompt when you start a session or the demo |
| **Do Not Disturb access** | Required by Android to change the ringer mode | On the **Live context** tab tap **Grant**, then switch **Logger** on in the list that opens |

Without Do Not Disturb access the app still recognises the context, but only **shows** the ringer
mode it would set ("Do Not Disturb access not granted: ringer changes are shown but not applied").

## Using the app

### Live context: the demo

1. Open the **Live context** tab and tap **Start demo**.
2. After about 5 seconds the recognised context appears in large text, with the ringer mode it has
   set underneath. The label updates every 2 seconds, based on the last 5 seconds of sensor data.
3. Below it you can see the live sensor values (acceleration mean and variability, rotation
   variability, light in lux, proximity) and the **last 10 classifications** with timestamps and
   ringer modes. The history is useful for checking what happened while the phone was in a pocket.
4. Tap **Stop demo** when finished. The ringer mode that was set before the demo is restored.

The demo keeps running with the screen off, so you can put the phone in a pocket.

**Tips for good results**

- **Table**: lay the phone **face up** on a solid surface and don't touch it. It must be almost
  perfectly still.
- **Pocket**: recognised from darkness (light near 0 lux).
- **hand_active / hand_idle**: hold and use the phone, or hold it still. In very bright rooms a
  hand-held phone tends to be shown as `hand_active`.
- After changing situation, wait **5–7 seconds** for the label to catch up.

### Chat: hear the ringer behaviour

1. Start the demo on the **Live context** tab first, so the ringer is being managed.
2. Open the **Chat** tab. It shows a simulated conversation with a contact.
3. Set **Delay (s)**: how many seconds until the message arrives. 10 s works for most situations;
   use 15–20 s if you want to put the phone in your pocket first.
4. Tap **Simulate incoming message**, put the phone into the situation you want to test, and wait.
   A real notification arrives and rings, vibrates or stays silent according to the recognised
   context. The message is also added to the chat thread.

### Logger: recording training data

1. Open the **Logger** tab.
2. Enter a **Participant ID** (letters, digits and `-` only).
3. Choose the **Label** for the situation you are about to record: `pocket`, `table`,
   `hand_active` or `hand_idle`.
4. Tap **Start 2:10 session** and put the phone into position. The status line shows the current
   phase:
   - the first **5 s** are a warm-up and are discarded (time to put the phone in place);
   - then **8 samples of 15 s** each are recorded;
   - the last **5 s** are discarded (time to pick the phone up again).

   Recording continues with the screen off. The phone **vibrates twice** when the session is complete.
5. **Stop early** ends the session before it finishes; the file is then saved with an
   `_incomplete` suffix.

**Recorded files** are listed under **Recordings**. Use **Share** (one file) or **Share all** to send
them off the phone, e.g. by email or to Google Drive. They are stored in the app's folder,
`Android/data/com.example.logger/files/`, and are named:

```
<label>_data_<participantId>_<unixSeconds>.csv
```

CSV columns:

| Column | Meaning |
|---|---|
| `timestamp_ms` | wall-clock time of the row (Unix ms) |
| `event_timestamp_ns` | sensor event time (`SensorEvent.timestamp`, ns since boot) |
| `sample_id` | which 15 s sample (1–8) the row belongs to |
| `sensor_type` | `accelerometer`, `gyroscope`, `light` or `proximity` |
| `x`, `y`, `z` | sensor values (light and proximity use `x` only) |

Sensors are recorded at `SENSOR_DELAY_GAME` (about 50 Hz for motion sensors). Light and proximity
only report when their value changes.

## How recognition works

Every 2 seconds the app summarises the previous 5 seconds into four features: average acceleration,
variability of acceleration, variability of rotation (gyroscope) and ambient light. A hybrid
classifier then decides the context:

1. **Hand-written rules** decide where the phone is: dark means `pocket`, motionless means `table`.
2. If the rules say the phone is in a hand, a **small decision tree** learned from recorded data
   decides between `hand_active` and `hand_idle`.

The code is in `app/src/main/java/com/example/logger/ContextClassifier.kt` (feature extraction,
rules and `CascadeDecision`). The learned tree is in `HandActivityTree.kt`; it is generated from
recorded data, so don't edit it by hand.

## Known limitations

- **Face-down table is recognised as `pocket`**: both are dark and still.
- **Proximity sensor**: on the Galaxy S22 the public proximity sensor only reports while the screen
  is on, so it is displayed but has no effect in practice. Light is used to detect a pocket instead.
- **hand_active vs hand_idle** is influenced by room brightness, because the training data for the
  two was recorded in different lighting.
- Trained on a small amount of data from one phone, so accuracy may be lower on other devices, for
  other people or in other environments.
- The label lags reality by a few seconds, because each decision looks at the last 5 seconds.

## Development

Run the unit tests. They check that the Kotlin decision logic reproduces the offline evaluation
exactly on 336 recorded windows:

```
./gradlew testDebugUnitTest
```

Project layout:

```
app/src/main/java/com/example/logger/
  MainActivity.kt            tabs and the Logger screen
  SensorLoggingService.kt    foreground service that records sensor sessions to CSV
  ContextClassifier.kt       feature extraction and decision logic (rules + cascade)
  HandActivityTree.kt        generated decision tree for hand_active vs hand_idle
  DemoService.kt             foreground service that runs live recognition and sets the ringer
  DemoScreens.kt             Live context and Chat screens
app/src/test/                unit tests and test vectors
```
