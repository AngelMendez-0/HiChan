package Hi_Chan;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hi_Chan.HiChan.java ("Highway Channel")
 *
 * Reads a GPS log, finds the nearest I-90 point for each reading using the
 * Hi_Chan.Preprocessor's CSV, works out direction of travel, and writes the GPS
 * log back out with a Channel ID appended as the last field.
 *
 * Channel ID format (FR-13):  # + I90 + STATE + DIR + "_" + CHANNEL
 *     #I90WAEB_290  -> eastbound I-90 in Washington, milepost 280-290
 *     #I90IDWB_10   -> westbound I-90 in Idaho, milepost 0-10
 *     #I90WA??_290  -> direction not known yet (FR-10)
 *
 * Rules from the vision statement:
 *   - Mileposts INCREASE going east and DECREASE going west (within a state).
 *   - Crossing the WA/ID line resets mileposts (Idaho starts at 0).
 *     WA -> ID means eastbound; ID -> WA means westbound.
 *   - Direction needs 3 GPS points: entry i is compared with entry i-2 (AD-6).
 *     Earlier entries get ?? and are back-filled once direction is known (FR-12).
 *   - If the GPS point repeats (truck stopped), reuse the prior Channel ID (FR-11).
 *   - A bad line stays in place ending with SKIPPED-Error:<reason> (FR-14).
 *
 * Usage: java Hi_Chan.HiChan segments.csv "20260922-160725 - I90EB.csv" I90EB_out.csv
 *        java Hi_Chan.HiChan -p 47.65384674 -117.3701775 segments.csv   (point mode, FR-15)
 */
public class HiChan {

    // Keep the GPS header and line ending so the output uses the same format
    private static String gpsHeader;
    private static String lineEnding = "\n";

    private static final String GPS_HEADER = "date time,latitude,longitude,altitude(m),speed(m/s),sat_used";
    private static final String USAGE = "Usage: java Hi_Chan.HiChan <lookup.csv> <gps.csv> <out.csv>"
            + " | java Hi_Chan.HiChan -p <latitude> <longitude> <lookup.csv>";

    // Runs the program: loads the lookup file, reads the GPS log, labels every entry,
    // fills in ?? once direction is known and writes the output file
    // Any problem prints one line, ERROR:<file>:<reason>, and exits with status 1
    public static void main(String[] args) {
        // -p as the first argument selects point mode (FR-15)
        if (args.length > 0 && HiChanConfig.POINT_MODE_FLAG.equals(args[0])) {
            runPointMode(args);
            return;
        } // end of if

        // Three file names are required: lookup, GPS input, and output
        if (args.length != 3){
            System.err.println(USAGE);
            System.exit(1);

            return;
        } // end of if

        // Remember which file is being used so errors name the right one
        String file = args[2];
        try {
            // Refuse either input, including another path or link to the same file
            Path output = Paths.get(args[2]).toAbsolutePath().normalize();
            for (int i = 0; i < 2; i++) {
                file = args[i];
                Path input = Paths.get(args[i]).toAbsolutePath().normalize();
                file = args[2];
                if (output.equals(input)
                        || (Files.exists(output) && Files.exists(input) && Files.isSameFile(output, input)))
                    throw new IOException("output file is an input file");
            } // end of for

            // Read both inputs, match the readings, fill in unknown directions and write the output
            file = args[0];
            Map<String, List<HighwaySegment>> index = loadIndex(args[0]);
            file = args[1];
            int[] counts = labelLog(args[1], args[2], index);

            System.out.println("Labeled " + counts[0] + " of " + counts[1] + " entries");
        } catch (IOException e) {
            System.err.println("ERROR:" + file + ":" + e.getMessage());
            System.exit(1);
        } catch (UncheckedIOException e) {
            // Write problems always belong to the output file
            System.err.println("ERROR:" + args[2] + ":" + e.getCause().getMessage());
            System.exit(1);
        } catch (InvalidPathException e) {
            System.err.println("ERROR:" + file + ":invalid file name");
            System.exit(1);
            
        } // end of try catch
    } // end of main

    // Runs point mode (FR-15): prints the Channel ID for one latitude and longitude
    // using the lookup file, which is never changed
    // Any problem prints one line, ERROR:<arg>:<reason>, and exits with status 1
    public static void runPointMode(String[] args) {
        // -p, latitude, longitude and the lookup file are required
        if (args.length != 4) {
            System.err.println(USAGE);
            System.exit(1);

            return;
        } // end of if

        // Remember which argument is being used so errors name the right one
        String arg = args[1];
        try {
            double lat = parseCoordinate(args[1], "latitude", 90);
            arg = args[2];
            double lon = parseCoordinate(args[2], "longitude", 180);

            arg = args[3];
            String id = labelPoint(lat, lon, loadIndex(args[3]));
            if (id == null) {
                arg = args[1] + "," + args[2];
                throw new IOException("no I-90 point near location");
            } // end of if

            System.out.println(id);
        } catch (InvalidPathException e) {
            System.err.println("ERROR:" + arg + ":invalid file name");
            System.exit(1);
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("ERROR:" + arg + ":" + e.getMessage());
            System.exit(1);

        } // end of try catch
    } // end of runPointMode

    // Reads a latitude or longitude typed on the command line, which must be between
    // -limit and limit. Throws IllegalArgumentException with "<name> not a number" or
    // "<name> out of range"
    public static double parseCoordinate(String text, String name, double limit) {
        double value;
        try {
            value = Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " not a number");
        } // end of try catch

        // NaN and Infinity parse but are not real coordinates
        if (Double.isNaN(value) || Double.isInfinite(value))
            throw new IllegalArgumentException(name + " not a number");
        if (value < -limit || value > limit)
            throw new IllegalArgumentException(name + " out of range");

        return value;
    } // end of parseCoordinate

    // Returns the Channel ID for one location, always with ?? because one point cannot
    // give direction (FR-10), or null when no I-90 point is near it. Searches like FR-06,
    // and an exact tie between different channels goes to the next-nearest point's channel
    public static String labelPoint(double lat, double lon, Map<String, List<HighwaySegment>> index) {
        // The lookup file's geohash length is the precision; a longer config hash is cut to it
        int precision = index.keySet().iterator().next().length();
        String hash = GeoHash.encode(lat, lon, HiChanConfig.GEOHASH_PRECISION);
        if (hash.length() > precision)
            hash = hash.substring(0, precision);

        // Only search neighboring cells when the location's own cell is empty
        List<HighwaySegment> candidates = pointsInCells(index, hash);
        if (candidates.isEmpty()) {
            for (String neighbor : GeoHash.neighbors(hash))
                candidates.addAll(pointsInCells(index, neighbor));
        } // end of if
        if (candidates.isEmpty())
            return null;

        // Nearest first; the points tied for nearest come before the next-nearest point
        candidates.sort(Comparator.comparingDouble(p -> GeoHash.haversineMiles(lat, lon, p.getLat(), p.getLon())));
        HighwaySegment best = candidates.get(0);
        double nearest = GeoHash.haversineMiles(lat, lon, best.getLat(), best.getLon());
        int tied = 1;
        while (tied < candidates.size()
                && GeoHash.haversineMiles(lat, lon, candidates.get(tied).getLat(), candidates.get(tied).getLon()) == nearest)
            tied++;

        // Take the tied point whose state and channel match the next-nearest point
        if (tied < candidates.size()) {
            String nextId = buildChannelId(candidates.get(tied), "??");
            for (int i = 0; i < tied; i++) {
                if (buildChannelId(candidates.get(i), "??").equals(nextId)) {
                    best = candidates.get(i);
                    break;
                } // end of if
            } // end of for
        } // end of if

        return buildChannelId(best, "??");
    } // end of labelPoint

    // Returns every lookup point in the cells whose geohash starts with the given hash,
    // so a hash shorter than the lookup's geohashes collects all the cells inside it
    private static List<HighwaySegment> pointsInCells(Map<String, List<HighwaySegment>> index, String hash) {
        List<HighwaySegment> points = new ArrayList<>();
        for (Map.Entry<String, List<HighwaySegment>> cell : index.entrySet())
            if (cell.getKey().startsWith(hash))
                points.addAll(cell.getValue());

        return points;
    } // end of pointsInCells

    // Reads the Preprocessor's lookup CSV into a map of geohash to every highway point
    // in that cell, so lookups are fast. Throws IOException if the file is missing,
    // unreadable, empty, has the wrong header or is not sorted by geohash
    public static Map<String, List<HighwaySegment>> loadIndex(String path) throws IOException {
        Map<String, List<HighwaySegment>> index = new HashMap<>();
        // Check the file before trying to read its rows
        Path file = Paths.get(path);
        if (!Files.exists(file))
            throw new IOException("file not found");
        if (!Files.isRegularFile(file) || !Files.isReadable(file))
            throw new IOException("file not readable");

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String header = reader.readLine();
            if (header == null)
                throw new IOException("file empty");
            if (!header.trim().equals("GEOHASH,ROUTE,STFIPS,BEGMP,ENDMP,LAT,LON,CHANNEL"))
                throw new IOException("wrong header line");

            String previousHash = null;
            String line;
            // Line 1 is the header
            int lineNumber = 1;
            
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                line = line.trim();
                if (line.isEmpty()) continue;

                // A bad lookup row stops the run and reports its line number
                HighwaySegment segment;
                try {
                    segment = HighwaySegment.fromCsvLine(line);
                } catch (IllegalArgumentException e){
                    throw new IOException("bad row at line " + lineNumber);
                } // end of try catch

                // Geohashes must stay in ascending order; repeated hashes are allowed
                String hash = segment.getGeohash();
                if (previousHash != null && hash.compareTo(previousHash) < 0)
                    throw new IOException("lookup file not sorted");
                // Start a new list the first time a geohash is seen, then add this point to it
                index.computeIfAbsent(hash, k -> new ArrayList<>()).add(segment);
                previousHash = hash;
            } // end of while
        } // end of try
        if (index.isEmpty()) throw new IOException("file empty");
        
        return index;
    } // end of loadIndex

    // Reads a GPS Logger CSV into a list of GpsRecords and remembers its header and line
    // ending for the output (NFR-D1). A bad line is kept in its place with its error
    // text and reported on the console with its line number
    public static List<GpsRecord> readGpsLog(String path) throws IOException {
        List<GpsRecord> records = new ArrayList<>();
        Path file = Paths.get(path);
        
        if (!Files.exists(file))
            throw new IOException("file not found");
        if (!Files.isRegularFile(file) || !Files.isReadable(file))
            throw new IOException("file not readable");

        // Read the original text so Windows and Unix line endings can be preserved
        String text = Files.readString(file, StandardCharsets.UTF_8);
        
        if (text.trim().isEmpty())
            throw new IOException("file empty");
        // Split on Windows (\r\n) or Unix (\n) line breaks; -1 keeps empty lines at the end
        String[] lines = text.split("\\r?\\n", -1);
        if (!lines[0].trim().equals(GPS_HEADER))
            throw new IOException("wrong header line");
        gpsHeader = lines[0];
        // Use the same line ending as the input file for the output
        lineEnding = text.contains("\r\n") ? "\r\n" : "\n";

        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().isEmpty())
                continue;

            // I + 1 because file lines are counted from 1
            records.add(parseGpsLine(line, i + 1));
        } // end of for
        if (records.isEmpty()) throw new IOException("file empty");

        return records;
    } // end of readGpsLog

    // Parses one GPS line. A bad line becomes a record that keeps its text and error so it
    // stays in its place, and is reported on the console with its line number (FR-14)
    private static GpsRecord parseGpsLine(String line, int lineNumber) {
        // Keep bad lines in their original positions with the parser's reason
        try {
            return GpsRecord.fromCsvLine(line);
        } catch (IllegalArgumentException e) {
            // Placeholder record that only keeps the original text so the line stays in its place
            GpsRecord bad = new GpsRecord(line, null, 0, 0, 0, 0, 0);
            bad.setErrorText(e.getMessage());
            System.out.println("Skipped line " + lineNumber + ": " + e.getMessage());

            return bad;
        } // end of try catch
    } // end of parseGpsLine

    // Labels a GPS log and writes the output while it reads (NFR-C2). Lines are held back
    // only until direction is known so their ?? can be back-filled (FR-12); the rest are
    // written right away. Returns {labeled entries, total entries}
    // A read problem throws IOException and a write problem throws UncheckedIOException
    public static int[] labelLog(String gpsPath, String outPath, Map<String, List<HighwaySegment>> index) throws IOException {
        Path file = Paths.get(gpsPath);

        if (!Files.exists(file))
            throw new IOException("file not found");
        if (!Files.isRegularFile(file) || !Files.isReadable(file))
            throw new IOException("file not readable");

        List<GpsRecord> window = new ArrayList<>();
        List<GpsRecord> pending = new ArrayList<>();
        PrintWriter writer = null;
        int labeled = 0;
        int total = 0;

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String header = nextLine(reader);
            // A file of only blank lines is empty; any other text must start with the header
            if (header == null || header.trim().isEmpty()) {
                String rest;
                while ((rest = nextLine(reader)) != null)
                    if (!rest.trim().isEmpty())
                        throw new IOException("wrong header line");
                throw new IOException("file empty");
            } // end of if

            // Use the same line ending as the input file for the output
            lineEnding = header.endsWith("\r") ? "\r\n" : "\n";
            gpsHeader = header.endsWith("\r") ? header.substring(0, header.length() - 1) : header;
            if (!gpsHeader.trim().equals(GPS_HEADER))
                throw new IOException("wrong header line");

            String line;
            // Line 1 is the header
            int lineNumber = 1;
            while ((line = nextLine(reader)) != null) {
                lineNumber++;
                if (line.endsWith("\r"))
                    line = line.substring(0, line.length() - 1);
                if (line.trim().isEmpty())
                    continue;

                GpsRecord record = parseGpsLine(line, lineNumber);
                labelRecord(record, window, index);
                total++;
                // Count labeled records without counting skipped lines
                if (record.getErrorText() == null && record.getChannelId() != null)
                    labeled++;

                // Direction is already known, so this line can be written now
                if (writer != null) {
                    writer.print(record.toOutputLine() + lineEnding);
                    continue;
                } // end of if

                // The first known direction back-fills every held line, then they are written
                pending.add(record);
                String id = record.getChannelId();
                if (record.getErrorText() == null && id != null && (id.contains("EB_") || id.contains("WB_"))) {
                    backfillChannelIds(pending);
                    writer = openOutput(outPath);
                    for (GpsRecord held : pending)
                        writer.print(held.toOutputLine() + lineEnding);
                    pending.clear();
                } // end of if
            } // end of while
            if (total == 0)
                throw new IOException("file empty");

            // Direction was never known, so the held lines keep ?? (FR-10)
            if (writer == null) {
                writer = openOutput(outPath);
                for (GpsRecord held : pending)
                    writer.print(held.toOutputLine() + lineEnding);
            } // end of if

            // PrintWriter stores write failures, so check before reporting success
            if (writer.checkError())
                throw new UncheckedIOException(new IOException("cannot write file"));
        } finally {
            if (writer != null)
                writer.close();
        } // end of try

        return new int[]{labeled, total};
    } // end of labelLog

    // Reads one line up to \n and returns it without the \n, or null at the end of the file
    // A \r before the \n is kept so the caller can tell CRLF from LF (NFR-D1)
    private static String nextLine(BufferedReader reader) throws IOException {
        int c = reader.read();
        if (c == -1)
            return null;

        StringBuilder line = new StringBuilder();
        while (c != -1 && c != '\n') {
            line.append((char) c);
            c = reader.read();
        } // end of while

        return line.toString();
    } // end of nextLine

    // Opens the output file and writes the GPS header with the new channel_id column
    // Throws UncheckedIOException if the file cannot be created
    private static PrintWriter openOutput(String path) {
        try {
            // Print the saved line ending explicitly instead of using the system default
            PrintWriter writer = new PrintWriter(Files.newBufferedWriter(Paths.get(path), StandardCharsets.UTF_8));
            writer.print(gpsHeader + ",channel_id" + lineEnding);

            return writer;
        } catch (IOException | InvalidPathException e) {
            throw new UncheckedIOException(new IOException("cannot write file"));
        } // end of try catch
    } // end of openOutput

    // Matches every good record to its nearest highway point and builds its Channel ID
    // A stopped truck reuses the previous Channel ID once direction is known
    public static void processRecords(List<GpsRecord> records, Map<String, List<HighwaySegment>> index) {
        // Good records since the last segment change, so direction never scans the whole log (NFR-C2)
        List<GpsRecord> window = new ArrayList<>();
        for (GpsRecord record : records)
            labelRecord(record, window, index);

    } // end of processRecords

    // Matches one record to its nearest highway point and builds its Channel ID
    // window holds the good records since the last segment change; this record is added
    // to it and older ones are dropped, keeping at least two before it for direction
    public static void labelRecord(GpsRecord record, List<GpsRecord> window, Map<String, List<HighwaySegment>> index) {
        if (record.getErrorText() != null)
            return;
        GpsRecord previous = window.isEmpty() ? null : window.get(window.size() - 1);

        // Match this reading, using the previous state to break an exact tie
        record.setGeohash(GeoHash.encode(record.getLatitude(), record.getLongitude()));
        // The first reading has no previous point to compare with
        HighwaySegment segment = findBestSegment(record, index, previous == null ? null : previous.getSegment());

        if (segment == null) {
            record.setErrorText("no I-90 point near reading");
            return;
        } // end of if
        record.setSegment(segment);
        window.add(record);

        // A stopped truck keeps its last known Channel ID and highway point
        if (record.isSameLocation(previous) && previous.getChannelId() != null && !previous.getChannelId().contains("??")) {
            record.setSegment(previous.getSegment());
            record.setChannelId(previous.getChannelId());
        } else {
            record.setChannelId(buildChannelId(segment, determineDirection(window, window.size() - 1)));
        } // end of if

        // Drop readings from before the last segment change, but keep the one two back for the compare
        while (window.size() > 3 && !isSameSegment(window.get(0).getSegment(), record.getSegment()))
            window.remove(0);

    } // end of labelRecord

    // True when two highway points come from the same NHPN segment (same state and mileposts)
    private static boolean isSameSegment(HighwaySegment a, HighwaySegment b) {
        return a.getStfips().equals(b.getStfips()) && a.getBegMp() == b.getBegMp() && a.getEndMp() == b.getEndMp();
    } // end of isSameSegment

    // Returns the highway point nearest the GPS reading (FR-06). Searches the reading's own
    // geohash cell first and the 8 neighboring cells only if it is empty. An exact tie
    // goes to the point in the same state as the previous reading
    public static HighwaySegment findBestSegment(GpsRecord record,
                                                 Map<String, List<HighwaySegment>> index,
                                                 HighwaySegment previous) {

        String hash = record.getGeohash();
        if (hash == null) {
            hash = GeoHash.encode(record.getLatitude(), record.getLongitude());
            record.setGeohash(hash);
        } // end of if

        // Only search neighboring cells when the reading's own cell is empty
        List<HighwaySegment> candidates = index.get(hash);
        if (candidates == null || candidates.isEmpty()) {
            candidates = new ArrayList<>();
            for (String neighbor : GeoHash.neighbors(hash)) {
                List<HighwaySegment> nearby = index.get(neighbor);
                if (nearby != null)
                    candidates.addAll(nearby);
            } // end of for
        } // end of if

        // Keep the closest point; an exact tie favors the previous point's state
        HighwaySegment best = null;
        double bestDistance = Double.POSITIVE_INFINITY;
        for (HighwaySegment candidate : candidates) {
            double distance = GeoHash.haversineMiles(record.getLatitude(), record.getLongitude(), candidate.getLat(), candidate.getLon());
            
            // Take this point if it is closer, or if it ties and is in the previous reading's state
            if (best == null || distance < bestDistance
                    || (distance == bestDistance && previous != null
                        && candidate.getStfips().equals(previous.getStfips())
                        && !best.getStfips().equals(previous.getStfips()))) {
                best = candidate;
                bestDistance = distance;
            } // end of if
        } // end of for
        
        return best;
    } // end of findBestSegment

    // Returns "EB", "WB" or "??" for record i by comparing it with the good record two
    // back A WA to ID crossing is EB and ID to WA is WB otherwise
    // increasing mileposts are EB and decreasing are WB
    public static String determineDirection(List<GpsRecord> records, int i) {
        GpsRecord current = records.get(i);
        if (current.getErrorText() != null || current.getSegment() == null)
            return "??";

        // Count back through good readings, ignoring malformed or unmatched lines
        GpsRecord previous = null;
        GpsRecord twoBack = null;
        
        // Walk backward until the two good readings before this one are found
        for (int j = i - 1; j >= 0; j--) {
            GpsRecord record = records.get(j);
            if (record.getErrorText() != null || record.getSegment() == null)
                continue;
            if (previous == null) {
                previous = record;
            } else {
                twoBack = record;
                break;
            } // end of if
        } // end of for
        if (twoBack == null)
            return "??";

        // A = point two good readings back, c = this reading's point
        HighwaySegment a = twoBack.getSegment();
        HighwaySegment c = current.getSegment();

        // State changes come first because mileposts reset at the WA/ID border
        if (HiChanConfig.STATE_WA.equals(a.getStfips()) && HiChanConfig.STATE_ID.equals(c.getStfips()))
            return "EB";
        if (HiChanConfig.STATE_ID.equals(a.getStfips()) && HiChanConfig.STATE_WA.equals(c.getStfips()))
            return "WB";

        // Compare this point with the point two good readings back
        // If BEGMP is the same, ENDMP decides
        if (c.getBegMp() > a.getBegMp()
                || (c.getBegMp() == a.getBegMp() && c.getEndMp() > a.getEndMp()))
            return "EB";
        if (c.getBegMp() < a.getBegMp()
                || (c.getBegMp() == a.getBegMp() && c.getEndMp() < a.getEndMp()))
            return "WB";

        // The same segment keeps the previous direction, if one is known
        // Read the direction from the previous Channel ID, e.g. "EB_" in #I90WAEB_290
        String id = previous.getChannelId();
        if (id != null && id.contains("EB_"))
            return "EB";
        if (id != null && id.contains("WB_"))
            return "WB";
        return "??";
    } // end of determineDirection

    // Turns a milepost into its 10-mile channel number (FR-08):
    // 0 to 10 -> 10, 10.1 to 20 -> 20, 20.1 to 30 -> 30 and so on
    public static int computeChannelNumber(double milepost) {
        // Round up, e.g. 6.8 / 10 = 0.68 -> 1 -> channel 10; an exact 10.0 stays in channel 10
        int channel = (int) Math.ceil(milepost / HiChanConfig.CHANNEL_MILES) * HiChanConfig.CHANNEL_MILES;
        // Milepost 0 rounds to 0, so it belongs to channel 10
        return channel == 0 ? HiChanConfig.CHANNEL_MILES : channel;
    } // end of computeChannelNumber

    // Builds the Channel ID for a highway point and direction, e.g. "#I90WAEB_290" (FR-13)
    public static String buildChannelId(HighwaySegment point, String direction) {
        if (point == null)
            return null;
        if (direction == null)
            direction = "??";

        // Use the channel already assigned to this highway point by the Preprocessor
        return HiChanConfig.CHANNEL_PREFIX + point.getRoute() + point.getStateAbbrev() + direction + "_" + point.getChannel();
    } // end of buildChannelId

    // Replaces ?? with the direction once it is known (FR-12). A log where direction is
    // never known keeps ?? (FR-10)
    public static void backfillChannelIds(List<GpsRecord> records) {
        // Find the first known direction so the earlier readings can use it
        String direction = null;
         
        for (GpsRecord record : records){
            String id = record.getChannelId();
             
            if (record.getErrorText() != null || id == null)
                continue;
             
            if (id.contains("EB_"))
                direction = "EB";
                 
            else if (id.contains("WB_"))
                direction = "WB";
             
            if (direction != null)
                break;
             
        } // end of for
        if (direction == null)
            return;

        // Each reading keeps its own state and channel; only the direction is filled in
        for (GpsRecord record : records) {
            String id = record.getChannelId();
          
            if (record.getErrorText() != null || id == null)
                continue;
            // Still unknown, so rebuild it with the direction found
            if (id.contains("??_"))
                record.setChannelId(buildChannelId(record.getSegment(), direction));
                 
            else if (id.contains("EB_"))
                direction = "EB";
                 
            else if (id.contains("WB_"))
                direction = "WB";
        } // end of for
         
    } // end of backfillChannelIds

    // Writes the output file: the GPS log's lines in the same order with the Channel ID
    // added as the last field using the input's line ending
    public static void writeOutput(List<GpsRecord> records, String path) throws IOException {
        
        // Print the saved line ending explicitly instead of using the system default
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(Paths.get(path), StandardCharsets.UTF_8))) {
            // Header line gets the new channel_id column
            writer.print(gpsHeader + ",channel_id" + lineEnding);
            
            for (GpsRecord record : records)
                writer.print(record.toOutputLine() + lineEnding);

            // PrintWriter stores write failures, so check before reporting success
            if (writer.checkError())
                throw new IOException("cannot write file");
        } catch (IOException | InvalidPathException e) {
            // Report any write problem with the same short message
            throw new IOException("cannot write file");
        } // end of try catch
    } // end of writeOutput
     
} // end of Hichan
