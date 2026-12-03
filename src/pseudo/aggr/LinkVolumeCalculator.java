package pseudo.aggr;

import java.io.*;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import pseudo.res.ETransport;

public class LinkVolumeCalculator {

	private static final long TIME_INTERVAL_MS = 3600L * 1000L;   // 1-hour bins
	private static final long DAY_MS = 24L * 3600L * 1000L;
	private static final long JST_OFFSET_MS = 9L * 3600L * 1000L; // UTC+9, no DST

	/** Hour-of-day (0..23) in JST from a unix epoch millisecond timestamp.
	 *  Trajectory timestamps are absolute epoch ms, so the offset must be taken
	 *  modulo 24h after shifting to JST. Dividing the raw timestamp yields hours
	 *  since 1970, which never matches the 0..23 keys write() looks up, so every
	 *  link came out as 24 zeros.
	 *
	 *  For trajectories whose column layout differs (business traffic, taxi),
	 *  use LinkVolumeCalculatorGeneric, which takes the column indices as
	 *  arguments and applies the same conversion. */
	private static long hourOfDayJST(long unixMs) {
		return ((unixMs + JST_OFFSET_MS) % DAY_MS + DAY_MS) % DAY_MS / TIME_INTERVAL_MS;
	}

	private static void calcurate(String filename, Map<String, Map<Long,Integer>> data) {
		System.out.println(filename);
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            while ((line = br.readLine()) != null) {	
            	String[] items = line.split(",", -1);
            	long time = hourOfDayJST(Long.valueOf(items[1]));
            	ETransport transport = ETransport.getType(Integer.valueOf(items[5]));
            	String link = String.valueOf(items[8]);
            	if (link.equals("") !=true && transport != ETransport.TRAIN) {
            		Map<Long,Integer> vols = data.containsKey(link) ? data.get(link) : new HashMap<>();
            		int volume = vols.containsKey(time) ? vols.get(time) : 0;
            		vols.put(time, volume+1);
            		data.put(link, vols);
            	}
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
	}

	public static void write(String filename, Map<String, Map<Long,Integer>> data) {
		long numSteps = DAY_MS / TIME_INTERVAL_MS;
		try(BufferedWriter bw = new BufferedWriter(new FileWriter(filename));){
			for (Map.Entry<String, Map<Long,Integer>> e : data.entrySet()) {
				Map<Long,Integer> vols = e.getValue();
				String line = String.format("%s", e.getKey());
				for (long i = 0; i < numSteps; i++) {
					int vol = vols.containsKey(i) ? vols.get(i) : 0;
					line = String.format("%s,%d", line, vol);
				}
				bw.write(line);
				bw.newLine();
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
	}
	
	public static void main(String[] args) throws IOException {
        String dir;
        InputStream inputStream = LinkVolumeCalculator.class.getClassLoader().getResourceAsStream("config.properties");
        if (inputStream == null) {
            throw new FileNotFoundException("config.properties file not found in the classpath");
        }
        Properties prop = new Properties();
        prop.load(inputStream);

        dir = prop.getProperty("root");
        String inputDir = String.format("%s/trajectory/", dir);
        String outputDir = String.format("%s/link_volume/", dir);
        int start = 22;
        int end = 22;

		//String input = "/home/ubuntu/Data/pseudo/trajectory/city/"; //args[0];
		//String output = "/home/ubuntu/Data/pseudo/link_volume.csv";//args[1];

        for (int i = start; i <= end; i++) {
            // create directory
            File prefDir = new File(outputDir, String.valueOf(i));
            System.out.println("Start prefecture:" + i + prefDir.mkdirs());
            File[] files = (new File(inputDir, String.valueOf(i))).listFiles();

            Map<String, Map<Long,Integer>> data = new HashMap<>();
            int count = 0;
            assert files != null;
            for (File file : files){
                System.out.printf("%d %d%n", count++, files.length);
                calcurate(file.getAbsolutePath(), data);
            }
            write(String.format("%s/link_volume.csv", prefDir.getAbsolutePath()), data);
        }
		

		System.out.println("end");
	}
}
