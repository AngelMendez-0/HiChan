# Hi_Chan (Highway Channel)

**Team 5, CSCD 350, Fall 2026**

| Role | Name |
| --- | --- |
| Team Lead | Angel M |
| Co-Developer | Mahara D |
| Co-Developer | Gabe W |

Hi_Chan labels truck GPS readings on Interstate 90 in Washington and Idaho with a **Channel ID**. The ID names the highway, the state, the direction of travel and the 10-mile stretch the truck is in.

```
#I90WAEB_290   eastbound I-90 in Washington, mileposts 280 to 290
#I90IDWB_10    westbound I-90 in Idaho, mileposts 0 to 10
#I90WA??_290   direction not known yet
```

It uses only the Java standard library. There is no database, no network and no third-party code.

---

## How it works

Hi_Chan is made of two programs:

| Program | When it runs | Input | Output |
| --- | --- | --- | --- |
| `Hi_Chan.Preprocessor` | Once | NHPN highway JSON (`I90_WA_ID.json`) | Lookup file `segments.csv`, sorted by geohash |
| `Hi_Chan.HiChan` | Once per GPS log | `segments.csv` + a GPS Logger CSV | A copy of the GPS log with the Channel ID added as the last field |

1. **Preprocessor:** reads the NHPN JSON and keeps only I-90 in WA (FIPS 53) and ID (FIPS 16). It splits segments at every 10-mile mark, geohashes each point at precision 5 and writes the points sorted by geohash.
2. **HiChan:**
   - Finds the nearest I-90 point for each GPS reading: first in the reading's own geohash cell, and in the 8 neighboring cells only if that cell is empty.
   - Works out the direction by comparing each reading with the reading two before it.
   - Keeps the last ID while the truck is stopped.
   - Back-fills `??` once the direction is known.

Direction rules:
- Mileposts go up eastbound and down westbound.
- Crossing from WA into ID is eastbound, and from ID into WA is westbound, because Idaho mileposts restart at 0.
- Fewer than 3 readings give `??`.

---

## Requirements

- Java 21 or newer (developed for Java 25)
- Windows, macOS or Linux

---

## Build

Run from the `Team5_HiChan_Project` folder:

```
javac -d out src/*.java Testers/*.java
```

---

## Usage

### 1. Build the lookup file (run once)

```
java -cp out Hi_Chan.Preprocessor res/I90_WA_ID.json segments.csv
```

Prints `Read 1275 features, wrote 8041 rows`.

### 2. Label a GPS log

```
java -cp out Hi_Chan.HiChan segments.csv "res/20260922-160725 - I90EB.csv" I90EB_out.csv
java -cp out Hi_Chan.HiChan segments.csv "res/20260922-131715 - I90WB.csv" I90WB_out.csv
```

Any file names work. Put quotes around names with spaces. The program prints `Labeled <k> of <n> entries`.

### 3. Point mode: the Channel ID of one location

```
java -cp out Hi_Chan.HiChan -p 47.65384674 -117.3701775 segments.csv
```

Prints only the Channel ID, e.g. `#I90WA??_290`. The direction is always `??`, because a single point cannot show direction.

---

## File formats

### GPS Logger input

```
date time,latitude,longitude,altitude(m),speed(m/s),sat_used
2026-09-22 23:07:25.000,47.65384674,-117.3701775,582.083,28.12,24
```

CRLF and LF line endings both work.

### Output

The input file is copied unchanged, with `,channel_id` added to the header and the Channel ID added to each line. The output uses the same line ending as the input.

```
date time,latitude,longitude,altitude(m),speed(m/s),sat_used,channel_id
2026-09-22 23:07:25.000,47.65384674,-117.3701775,582.083,28.12,24,#I90WAEB_290
```

A malformed line keeps its text, ends with `,SKIPPED-Error:<reason>`, and the run continues.

### Lookup file (`segments.csv`)

```
GEOHASH,ROUTE,STFIPS,BEGMP,ENDMP,LAT,LON,CHANNEL
c2kz3,I90,16,0.0,6.825,47.7098890001773,-116.993985000407,10
```

### Channel ID

Format: `#I90<WA|ID><EB|WB|??>_<NN>`, where `NN` is the upper milepost of the 10-mile stretch (10, 20, ... 300).

---

## Errors

Every error prints one line to stderr and exits with status 1. Input files are never changed.

| Problem | Message |
| --- | --- |
| Wrong number of arguments | `Usage: ...` |
| Missing file | `ERROR:<file>:file not found` |
| Unreadable file or folder | `ERROR:<file>:file not readable` |
| Empty file | `ERROR:<file>:file empty` |
| Wrong header | `ERROR:<file>:wrong header line` |
| Lookup not sorted | `ERROR:<file>:lookup file not sorted` |
| Bad lookup row | `ERROR:<file>:bad row at line <n>` |
| Bad or cut-off JSON | `ERROR:<file>:bad value in JSON` / `no road features found` |
| Output is an input file | `ERROR:<out>:output file is an input file` |
| Cannot write output | `ERROR:<out>:cannot write file` |
| Invalid file name | `ERROR:<file>:invalid file name` |
| Point mode: bad coordinate | `ERROR:<arg>:latitude not a number` / `longitude out of range` |
| Point mode: far from I-90 | `ERROR:<lat>,<lon>:no I-90 point near location` |

---

## Testing

Run from the `Team5_HiChan_Project` folder after building:

```
java -cp out Testers.AllTesters
```

It prints `All testers passed.` Each class has its own tester. The testers also run both programs end to end on the sample logs in `res/`.

---

## Project layout

```
README.md
Team5_HiChan_Project/
  src/       Preprocessor, HiChan, GeoHash, HighwaySegment, GpsRecord, HiChanConfig  (package Hi_Chan)
  Testers/   One tester per class, plus AllTesters                                  (package Testers)
  res/       I90_WA_ID.json and the two sample GPS logs (EB and WB)
```

All settings (highway, state codes, geohash precision, channel size, point-mode flag) are in `HiChanConfig.java`.

---

## Data source

Highway data: **National Highway Planning Network (NHPN)**, U.S. Department of Transportation.
