package pseudo.aggr;

import java.io.*;
import java.util.HashMap;
import java.util.Map;

/**
 * Generic variant of LinkVolumeCalculator that accepts arbitrary column
 * indices and a header-skip flag. Use this for trajectory files whose
 * column layout differs from the standard pseudo-PFLOW format (e.g. truck,
 * taxi exports).
 *
 * Usage:
 *   mvn exec:java -Dexec.mainClass=pseudo.aggr.LinkVolumeCalculatorGeneric \
 *     -Dexec.args="&lt;inputDir&gt; &lt;outputFile&gt; [linkCol=10] [timeCol=2] [skipHeader=true]"
 *
 * Examples:
 *   # Truck (link in col 10, time in col 2, header present)
 *   mvn exec:java -Dexec.mainClass=pseudo.aggr.LinkVolumeCalculatorGeneric \
 *     -Dexec.args="/mnt/free/north/output/trajectory/truck \
 *                  /mnt/free/north/output/link_volume/truck/link_volume.csv 10"
 *
 *   # Taxi (link in col 11)
 *   mvn exec:java -Dexec.mainClass=pseudo.aggr.LinkVolumeCalculatorGeneric \
 *     -Dexec.args="/mnt/free/north/output/trajectory/taxi/tokyo \
 *                  /mnt/free/north/output/link_volume/taxi/tokyo/link_volume.csv 11"
 *
 * Output format: one row per link_id, columns are
 *   link_id, vol_hour_00, vol_hour_01, ..., vol_hour_23
 */
public class LinkVolumeCalculatorGeneric {

	private static final long HOUR_MS = 3600L * 1000L;
	private static final long JST_OFFSET_MS = 9L * HOUR_MS; // Japan = UTC+9, no DST

	/** Hour-of-day in JST (0-23) from a unix epoch millisecond timestamp. */
	private static long hourOfDayJST(long unixMs) {
		return ((unixMs + JST_OFFSET_MS) / HOUR_MS) % 24L;
	}

	private static void calculate(String filename, Map<String, Map<Long, Integer>> data,
								  int timeCol, int linkCol, boolean skipHeader,
								  int transportCol, java.util.Set<Integer> excludeTransport,
								  int pidCol, boolean dedupConsecutive) {
		System.out.println(filename);
		// Vehicle-pass mode: collapse a contiguous run of rows with the same
		// (pid, link) to a single count, so a slow/dwelling agent that deposits
		// several trajectory points on one link is counted once (like a real
		// cross-section vehicle count) rather than once per point. Trajectory
		// rows are contiguous per pid, so a non-contiguous return to the same
		// link (e.g. a round trip) starts a new run and is counted again.
		String prevPid = null, prevLink = null;
		try (BufferedReader br = new BufferedReader(new FileReader(filename))) {
			String line;
			if (skipHeader) {
				br.readLine();
			}
			while ((line = br.readLine()) != null) {
				String[] items = line.split(",", -1);
				if (items.length <= Math.max(timeCol, linkCol)) {
					continue;
				}
				String link = items[linkCol];
				if (link.isEmpty()) {
					continue;
				}
				if (!excludeTransport.isEmpty() && transportCol >= 0 && items.length > transportCol) {
					try {
						if (excludeTransport.contains(Integer.parseInt(items[transportCol]))) {
							continue;
						}
					} catch (NumberFormatException ignored) { }
				}
				if (dedupConsecutive && pidCol >= 0 && items.length > pidCol) {
					String pid = items[pidCol];
					if (link.equals(prevLink) && pid.equals(prevPid)) {
						continue;   // same (pid,link) as previous kept row -> same pass
					}
					prevPid = pid; prevLink = link;
				}
				long time;
				try {
					time = hourOfDayJST(Long.parseLong(items[timeCol]));
				} catch (NumberFormatException e) {
					continue;
				}
				Map<Long, Integer> vols = data.computeIfAbsent(link, k -> new HashMap<>());
				vols.merge(time, 1, Integer::sum);
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed reading " + filename, e);
		}
	}

	public static void write(String filename, Map<String, Map<Long, Integer>> data) {
		long numSteps = 24;
		File parent = new File(filename).getParentFile();
		if (parent != null) parent.mkdirs();
		try (BufferedWriter bw = new BufferedWriter(new FileWriter(filename))) {
			for (Map.Entry<String, Map<Long, Integer>> e : data.entrySet()) {
				Map<Long, Integer> vols = e.getValue();
				StringBuilder sb = new StringBuilder(e.getKey());
				for (long i = 0; i < numSteps; i++) {
					sb.append(',').append(vols.getOrDefault(i, 0));
				}
				bw.write(sb.toString());
				bw.newLine();
			}
		} catch (Exception e) {
			throw new RuntimeException("Failed writing " + filename, e);
		}
	}

	public static void main(String[] args) throws IOException {
		if (args.length < 2) {
			System.err.println("Usage: LinkVolumeCalculatorGeneric <inputDir> <outputFile> "
					+ "[linkCol=10] [timeCol=2] [skipHeader=true] "
					+ "[transportCol=-1] [excludeTransport=-1]");
			System.err.println("  excludeTransport accepts a comma-separated list, e.g. \"1,4\" "
					+ "to exclude both WALK(1) and TRAIN(4). -1 disables filtering.");
			System.exit(1);
		}
		String inputDir = args[0];
		String outputFile = args[1];
		int linkCol = args.length > 2 ? Integer.parseInt(args[2]) : 10;
		int timeCol = args.length > 3 ? Integer.parseInt(args[3]) : 2;
		boolean skipHeader = args.length > 4 ? Boolean.parseBoolean(args[4]) : true;
		int transportCol = args.length > 5 ? Integer.parseInt(args[5]) : -1;
		java.util.Set<Integer> excludeTransport = new java.util.HashSet<>();
		if (args.length > 6) {
			for (String tok : args[6].split(",")) {
				tok = tok.trim();
				if (tok.isEmpty()) continue;
				int v = Integer.parseInt(tok);
				if (v >= 0) excludeTransport.add(v);
			}
		}
		int pidCol = args.length > 7 ? Integer.parseInt(args[7]) : -1;
		boolean dedupConsecutive = args.length > 8 && Boolean.parseBoolean(args[8]);

		File inDir = new File(inputDir);
		File[] files = inDir.listFiles((d, name) -> name.endsWith(".csv"));
		if (files == null || files.length == 0) {
			System.err.println("No CSV files found in: " + inputDir);
			System.exit(2);
		}
		System.out.printf("Input dir: %s (%d files)%n", inputDir, files.length);
		System.out.printf("Output file: %s%n", outputFile);
		System.out.printf("Columns: time=%d, link=%d, skipHeader=%s, transportCol=%d, excludeTransport=%s%n",
				timeCol, linkCol, skipHeader, transportCol, excludeTransport);

		Map<String, Map<Long, Integer>> data = new HashMap<>();
		int count = 0;
		for (File file : files) {
			System.out.printf("[%d/%d] ", ++count, files.length);
			calculate(file.getAbsolutePath(), data, timeCol, linkCol, skipHeader,
					transportCol, excludeTransport, pidCol, dedupConsecutive);
		}
		write(outputFile, data);
		System.out.printf("Done. %d unique links written to %s%n", data.size(), outputFile);
	}
}
