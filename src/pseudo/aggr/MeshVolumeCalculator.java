package pseudo.aggr;

import java.io.*;
import java.util.*;

import jp.ac.ut.csis.pflow.geom2.Mesh;
import jp.ac.ut.csis.pflow.geom2.MeshUtils;

public class MeshVolumeCalculator {

	private static final long TIME_INTERVAL_MS = 360 * 1000;   // 6-minute bins
	private static final long DAY_MS = 24L * 3600L * 1000L;
	private static final long JST_OFFSET_MS = 9L * 3600L * 1000L; // UTC+9, no DST

	/** 6-min step-of-day (0..239) in JST from a unix epoch millisecond timestamp.
	 *  Trajectory timestamps are absolute epoch ms, so we must take time-of-day
	 *  (mod 24h) after shifting to JST — otherwise step overflows past maxSteps
	 *  and every agent stays frozen in their first mesh. */
	private static int stepOfDayJST(long unixMs) {
		long jst = ((unixMs + JST_OFFSET_MS) % DAY_MS + DAY_MS) % DAY_MS;
		return (int) (jst / TIME_INTERVAL_MS);
	}

	private static void calcurate(String filename, Map<String, List<Integer>> data) {
		System.out.println(filename);
		try (BufferedReader br = new BufferedReader(new FileReader(filename));){
            String line;
            int preid = 0, prestep = 0;
            int maxSteps = (int) (DAY_MS / TIME_INTERVAL_MS);
            List<Integer> vals = null, prevals = null;
            while ((line = br.readLine()) != null) {
            	String[] items = line.split(",");
            	int id = Integer.valueOf(items[0]);
            	int step = stepOfDayJST(Long.valueOf(items[1]));
            	double lon = Double.valueOf(items[3]);
            	double lat = Double.valueOf(items[4]);
            	
            	// create a list
            	Mesh mesh = MeshUtils.createMesh(4, lon, lat);
            	String code = mesh.getCode();
            	if (data.containsKey(code)){
            		vals = data.get(code);
            	}else {
            		vals = new ArrayList<>();
            		for (int i = 0; i < maxSteps; i++) {
            			vals.add(0);
            		}
            		data.put(code, vals);
            	}
            
            	// set value to list
            	if (preid != id) {
            		// 0 ~ time
                	for (int i = 0; i <= step && i < maxSteps; i++) {
                		vals.set(i, vals.get(i)+1);
                	}
                	// time ~ max 
                	if (prevals != null) {
                		for (int i = prestep; i < maxSteps; i++) {
                			prevals.set(i, prevals.get(i)+1);
	                	}
						// data.put(code, prevals);
                	}
            	}else {
            		for (int i = prestep+1; i <= step && i < maxSteps; i++) {
                		vals.set(i, vals.get(i)+1);
                	}
            	}
           
            	preid = id;
            	prestep = step;
            	prevals = vals;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
	}
	
	
	public static void write(String filename, Map<String, List<Integer>> data) {
		try(BufferedWriter bw = new BufferedWriter(new FileWriter(filename));){
			for (Map.Entry<String, List<Integer>> e : data.entrySet()) {
				List<Integer> vols = e.getValue();
				String line = String.format("%s", e.getKey());
				for (int i = 0; i < vols.size(); i++) {
					int vol = vols.get(i);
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
		// CLI mode:  MeshVolumeCalculator <inputDir> <outputFile>
		//   <inputDir>  = directory of trajectory_*.csv (all treated as one set)
		//   <outputFile>= mesh_volume.csv (area, 240 six-min bins, 500m mesh)
		// Trajectory layout assumed: pid,timeMs,dt,lon,lat,...  (v2/v3 standard).
		if (args.length >= 2) {
			String inputDir = args[0];
			String outputFile = args[1];
			File inDir = new File(inputDir);
			File[] files = inDir.listFiles((d, n) -> n.endsWith(".csv"));
			if (files == null || files.length == 0) {
				System.err.println("No CSV files in: " + inputDir);
				System.exit(2);
			}
			Arrays.sort(files);
			System.out.printf("Input dir: %s (%d files) -> %s%n", inputDir, files.length, outputFile);
			Map<String, List<Integer>> data = new HashMap<>();
			int count = 0;
			for (File file : files) {
				System.out.printf("[%d/%d] ", ++count, files.length);
				calcurate(file.getAbsolutePath(), data);
			}
			File parent = new File(outputFile).getParentFile();
			if (parent != null) parent.mkdirs();
			write(outputFile, data);
			System.out.printf("Done. %d meshes written to %s%n", data.size(), outputFile);
			return;
		}

		// Legacy config-driven mode (root/trajectory/<pref>/ -> root/mesh_volume/<pref>/)
        InputStream inputStream = MeshVolumeCalculator.class.getClassLoader().getResourceAsStream("config.properties");
        if (inputStream == null) {
            throw new FileNotFoundException("config.properties file not found in the classpath");
        }
        Properties prop = new Properties();
        prop.load(inputStream);

        String dir = prop.getProperty("root");
        String inputDir = String.format("%s/trajectory/", dir);
        String outputDir = String.format("%s/mesh_volume/", dir);
        int start = 22;
        int end = 22;

        for (int i = start; i <=end; i++) {
            File prefDir = new File(outputDir, String.valueOf(i));
            System.out.println("Start prefecture:" + i + prefDir.mkdirs());
            File[] files = (new File(inputDir, String.valueOf(i))).listFiles();

            assert files != null;
            Arrays.sort(files);
            Map<String, List<Integer>> data = new HashMap<>();

            int count = 0;
            for (File file : files) {
                System.out.printf("%d %d%n", count++, files.length);
                calcurate(file.getAbsolutePath(), data);
            }
            write(String.format("%s/mesh_volume.csv", prefDir.getAbsolutePath()), data);
        }
		System.out.println("end");
	}
}
