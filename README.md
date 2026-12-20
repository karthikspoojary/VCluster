# VCluster

**A BLE-connected digital instrument cluster with an Android companion app.**

VCluster is a prototype vehicle instrument cluster. An ESP32 drives a 2.8-inch touchscreen with four pages (Home, Map, Trip, Health). It reads two analog inputs for fuel and battery, and it talks to an Android phone over Bluetooth Low Energy (BLE) using a custom GATT profile. The phone supplies GPS speed, destination search, routing and map data. It sends turn-by-turn instructions, live speed and a simplified road map to the cluster, and the cluster sends fuel level and battery voltage back.

Built for the **Visteon Scholars programme**, December 2026.

| | |
|---|---|
| Team | Stevin Dsouza, Karthik S Poojary, Harshith Shetty (St. Joseph Engineering College, Mangaluru) and Navami (Sahyadri College of Engineering and Management, Mangaluru) |
| Controller | ESP32 Dev Module (ESP32-WROOM-32D) |
| Display | 2.8-inch ILI9341 SPI TFT, 320 x 240, resistive touch |
| Phone app | Android (Kotlin, Jetpack Compose) |

> **Display note.** Visteon's minimum specification asks for a 5-inch display. The original display stopped working during development, and the team asked Visteon whether a 2.8-inch display could be used. Visteon replied "Yes, please proceed." (email of 13 Dec 2026, reproduced in the report). Fuel and battery are simulated with potentiometers, and no real vehicle sensors were tested.

## Screenshots

| | | |
|---|---|---|
| ![Prototype](docs/images/cluster-prototype.jpeg) | ![Cluster Map page](docs/images/cluster-map.jpeg) | ![App screens](docs/images/app-screens.png) |
| Complete prototype | Cluster Map page | Android app screens |


## Features

**Cluster (ESP32)**

- Four touch pages: Home, Map, Trip, Health
- Fuel and battery read on two ADC pins (20-sample average every 300 ms)
- Low-battery (below 11.0 V) and low-fuel (15 percent or below) warnings raised by the cluster itself, so they work without the phone
- Turn arrow, distance and turn name from the phone
- Live speed from the phone, reset to 0 after 5 s without data
- Simplified live road map with touch zoom (300 x 150 pixel north-up view)
- Trip estimate: distance, average speed, maximum speed, connected time
- Rejects malformed or out-of-range packets without crashing

**Android app**

- BLE scan, connect, automatic reconnect, one operation queue for all GATT operations
- Live GPS speed sent once per second (never mixed with simulated speed)
- Destination search, route preview, turn-by-turn navigation, re-routing when off route
- Trip statistics, eco score, trip history
- Demo mode with clearly labelled simulated speed and turns, for indoor demonstrations
- Find-my-car, petrol-station finder when fuel is low, crash-alert prototype

## How it works

```
Fuel pot ----> GPIO35 --+
                        +--> ESP32 + 2.8" TFT  <==== BLE (GATT, text packets) ====>  Android app
Battery pot -> GPIO34 --+    (UI, warnings,                                          (GPS, search, routing,
                              BLE server)                                             map data, trip stats)
                                                                                           |
                                                                                    Internet (phone only)
```

The ESP32 is the BLE peripheral and GATT server. The phone is the central and GATT client. Only the phone uses GPS and the internet.

## Repository layout

```
VCluster/
├── app/            Android application module (Kotlin, Jetpack Compose)
├── gradle/         Gradle wrapper files
├── firmware/       ESP32 sketch and TFT_eSPI display configuration
├── docs/           Photographs
└── README.md
```

## Hardware

### Parts

| Item | Specification | Qty |
|---|---|---|
| Microcontroller | ESP32 Dev Module, ESP32-WROOM-32D, USB-C | 1 |
| Display | 2.8-inch ILI9341 SPI TFT, 320 x 240, resistive touch | 1 |
| Potentiometers | 10 kilo-ohm | 2 |
| Breadboard and jumper wires | Half-size breadboard | 1 set |
| Power | 5 V USB supply and data-capable USB-C cable | 1 |
| Phone | BLE-capable Android 8 or later | 1 |

### Pin connections

| Function | ESP32 pin |
|---|---|
| Battery input (potentiometer wiper) | GPIO34 |
| Fuel input (potentiometer wiper) | GPIO35 |
| TFT SCLK | GPIO18 |
| TFT MOSI | GPIO23 |
| TFT CS | GPIO32 |
| TFT DC | GPIO27 |
| TFT RST | GPIO33 |
| Touch CS | GPIO21 |
| Touch data out (T_OUT), the shared MISO line | GPIO19 |
| Display SDO (MISO) | not connected (the firmware never reads from the display) |
| Touch IRQ | not connected (TFT_eSPI polls the touch controller) |
| Display VCC | VIN (5 V from USB) |
| Display backlight LED | 3.3 V |
| Potentiometers | outer legs on 3.3 V and GND, wiper on the ADC pin |

The display and the touch controller share the SPI clock (GPIO18) and data-in (GPIO23) lines. The TFT and touch pins are defined in `firmware/tft_espi/User_Setup.h`, which is the reference if it differs from this table.

### Analog inputs

Each potentiometer has its outer legs on 3.3 V and GND and its wiper on the ADC pin.

| Input | Conversion in firmware |
|---|---|
| Fuel (GPIO35) | Raw 0 to 4095 maps to 0 to 100 percent |
| Battery (GPIO34) | Raw 0 to 4095 maps to 10.0 to 14.0 V (a simulation of a vehicle battery) |

> **Safety.** Never connect a real 12 V battery directly to an ESP32 pin. A real battery needs a voltage divider (for example 100 kilo-ohm over 22 kilo-ohm) so that no input exceeds 3.3 V. Change wiring with the power off.

## Build and run

### 1. Firmware (ESP32)

1. Install **Arduino IDE 2.x**.
2. Add the ESP32 board package: Boards Manager, search `esp32`, install "esp32 by Espressif Systems".
3. Install **TFT_eSPI** from the Library Manager.
4. Copy `firmware/tft_espi/User_Setup.h` over `Documents/Arduino/libraries/TFT_eSPI/User_Setup.h` (keep a backup of the original).
5. Open `firmware/Vcluster_LiveMap/VCluster.ino`.
6. Select **Tools, Board, ESP32 Dev Module** and the correct port.
7. Click Upload. If it cannot connect, hold the BOOT button while uploading.
8. Open the Serial Monitor at 115200 baud. You should see `BLE ready: Vcluster`.

If touches land in the wrong place, adjust the `calData` values in the sketch.

### 2. Android app

1. Install **Android Studio** and open the repository root folder.
2. Wait for the Gradle sync. If it reports an SDK path error, delete `local.properties` and sync again. If it reports a missing SDK platform, install the platform named in the error through the SDK Manager (the compile SDK is set in `app/build.gradle.kts`).
3. On a real phone, turn on Developer options and USB debugging. The emulator has no Bluetooth.
4. Run the app and accept the Bluetooth, nearby-devices and location permissions.
5. To make an installable file: Build, Build Bundle(s) / APK(s), Build APK(s).

The app needs no API key. Map tiles come from OpenStreetMap, and the optional tile-provider key in `RouteMap.kt` is left empty. Never commit a real key.

## Using it

1. Power the cluster. A splash screen appears, then the Home page.
2. Open the app, go to the **Cluster** tab and tap **Scan for cluster**, then tap **Vcluster**.
3. Fuel and battery appear in the app. Turn the potentiometers and both the cluster and the app follow.
4. **Demo tab** (indoors): start demo mode, set a speed, and press Left, Right, Straight or U-turn. The data is simulated and labelled, and the cluster shows it.
5. **Drive tab**: search a destination, then Start drive (real GPS) or Simulate drive. The cluster shows turns, speed and the live map. Tap + or - on the Map page to zoom.
6. Switch phone Bluetooth off and on. The cluster shows BLE OFF and the app reconnects.

## BLE profile

Device name: `Vcluster`. All values are plain text. Navigation and speed use write with response.

Service UUID: `12345678-1234-1234-1234-123456789abc`. Each characteristic UUID is the same with a different last character (for example `12345678-1234-1234-1234-123456789ab1`).

| Characteristic | UUID ends | Properties | Direction | Format | Example |
|---|---|---|---|---|---|
| Battery | `ab1` | Read, Notify | Cluster to phone | Volts, two decimals | `12.65` |
| Fuel | `ab2` | Read, Notify | Cluster to phone | Whole percent, 0 to 100 | `75` |
| Navigation | `ab3` | Write | Phone to cluster | `DIRECTION,metres` or `CLEAR`. Directions: `STRAIGHT`, `LEFT`, `RIGHT`, `UTURN` | `LEFT,200` |
| Speed | `ab4` | Write | Phone to cluster | Whole km/h, 0 to 300 | `45` |
| Roads | `ab5` | Write | Phone to cluster | `R,frame,x1,y1,x2,y2` | `R,3,0,75,299,75` |
| Route | `ab6` | Write | Phone to cluster | `P,frame,x1,y1,x2,y2` | `P,3,150,140,150,75` |
| Position | `ab7` | Write | Phone to cluster | `V,frame,x,y,heading` | `V,3,150,140,90` |
| Map control | `ab8` | Write, Notify | Both | `BEGIN,frame`, `END,frame`, `CLEAR` (phone). `ZOOM_IN`, `ZOOM_OUT` (cluster) | `BEGIN,3` |

**Map frames.** The viewport is 300 x 150 pixels, north up. A frame is `BEGIN`, up to 60 road segments, up to 40 route segments, a position, then `END`. The cluster draws only after `END`. Frame numbers 1 to 9 keep every packet within the default 20-byte BLE payload.

**Testing the cluster without the app.** Use the free **nRF Connect** app on a phone, connect to `Vcluster`, and write text (UTF-8) to the characteristics above. For example, write `LEFT,200` to the Navigation characteristic and a left arrow with 200 m appears.
