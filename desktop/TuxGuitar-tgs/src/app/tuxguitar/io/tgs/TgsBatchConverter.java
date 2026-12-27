package app.tuxguitar.io.tgs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.BufferedOutputStream;
import java.util.ArrayList;
import java.util.List;

import app.tuxguitar.io.base.TGSongReader;
import app.tuxguitar.io.base.TGSongReaderHandle;
import app.tuxguitar.io.base.TGSongWriterHandle;
import app.tuxguitar.io.musicxml.MusicXMLSongWriter;
import app.tuxguitar.song.factory.TGFactory;
import app.tuxguitar.song.models.TGSong;

/**
 * Headless batch converter for TuxGuitar song files. No SWT/GUI required.
 *
 * For each input .tg (or .tgs) song it can produce:
 *   <stem>.tgs            plain-text TGS v1 representation
 *   <stem>.tg.musicxml    MusicXML exported straight from the source song
 *   <stem>.tgs.musicxml   MusicXML exported after a tg -> tgs -> read round-trip
 *
 * Usage:
 *   tgsbatch [options] <source ...>
 *
 * Options:
 *   -o, --output DIR     output root (default: ./converted); directory
 *                        structure below each source folder is preserved
 *   -R, --recursive      recurse into sub-directories of source folders
 *   -f, --formats LIST   comma-separated subset: tgs,mxltg,mxltgs (default: all)
 *   -i, --inputs LIST    input extensions to pick up (default: tg,tgs)
 *   -h, --help           show this help
 */
public class TgsBatchConverter {

	private static final String[] TG_EXTENSIONS = {"tg", "tgs"};

	private File outputRoot;
	private boolean recursive;
	private List<String> formats = new ArrayList<String>();
	private List<String> inputExtensions = new ArrayList<String>();

	public static void main(String[] args) {
		TgsBatchConverter converter = new TgsBatchConverter();
		List<File> sources = new ArrayList<File>();

		for(int i = 0 ; i < args.length ; i ++){
			String arg = args[i];
			if ("-h".equals(arg) || "--help".equals(arg)) {
				usage();
				System.exit(0);
			} else if ("-o".equals(arg) || "--output".equals(arg)) {
				converter.outputRoot = new File(nextArg(args, ++i, arg));
			} else if ("-R".equals(arg) || "--recursive".equals(arg)) {
				converter.recursive = true;
			} else if ("-f".equals(arg) || "--formats".equals(arg)) {
				for(String format : nextArg(args, ++i, arg).split(",")){
					String trimmed = format.trim();
					if (!trimmed.isEmpty()) {
						converter.formats.add(trimmed);
					}
				}
			} else if ("-i".equals(arg) || "--inputs".equals(arg)) {
				for(String extension : nextArg(args, ++i, arg).split(",")){
					String trimmed = extension.trim().toLowerCase();
					while (trimmed.startsWith(".")) {
						trimmed = trimmed.substring(1);
					}
					if (!trimmed.isEmpty()) {
						converter.inputExtensions.add(trimmed);
					}
				}
			} else if (arg.startsWith("-")) {
				System.err.println("tgsbatch: unknown option '" + arg + "'");
				usage();
				System.exit(2);
			} else {
				File file = new File(arg);
				if (!file.exists()) {
					System.err.println("tgsbatch: source not found: " + arg);
					System.exit(2);
				}
				sources.add(file);
			}
		}

		if (sources.isEmpty()) {
			usage();
			System.exit(2);
		}
		if (converter.outputRoot == null) {
			converter.outputRoot = new File("converted");
		}
		if (converter.formats.isEmpty()) {
			converter.formats.add("tgs");
			converter.formats.add("mxltg");
			converter.formats.add("mxltgs");
		}

		int failures = converter.run(sources);
		System.exit(failures == 0 ? 0 : 1);
	}

	private static String nextArg(String[] args, int index, String option) {
		if (index >= args.length) {
			System.err.println("tgsbatch: missing value for " + option);
			System.exit(2);
		}
		return args[index];
	}

	private int run(List<File> sources) {
		int converted = 0;
		int failed = 0;
		for(File source : sources){
			int[] result = processSource(source);
			converted += result[0];
			failed += result[1];
		}
		System.out.println("tgsbatch: " + converted + " song(s) converted, " + failed + " failed");
		return failed;
	}

	private int[] processSource(File source) {
		if (source.isDirectory()) {
			int ok = 0;
			int bad = 0;
			for(File child : listSorted(source.listFiles())){
				if (child.isDirectory()) {
					if (recursive) {
						int[] sub = processSource(child);
						ok += sub[0];
						bad += sub[1];
					}
				} else if (isSongFile(child)) {
					int[] one = convertOne(child, source.getParentFile());
					ok += one[0];
					bad += one[1];
				}
			}
			return new int[]{ok, bad};
		}
		return convertOne(source, source.getParentFile());
	}

	private int[] convertOne(File songFile, File baseDir) {
		String relative = relativize(songFile, baseDir);
		try {
			TGSong song = readSong(songFile);
			app.tuxguitar.song.managers.TGSongManager manager = new app.tuxguitar.song.managers.TGSongManager();
			manager.updatePreciseStart(song);
			manager.autoCompleteSilences(song);

			boolean wantTgs = formats.contains("tgs");
			boolean wantMxlFromTg = formats.contains("mxltg");
			boolean wantMxlFromTgs = formats.contains("mxltgs");

			byte[] tgsBytes = null;
			if (wantTgs) {
				tgsBytes = writeTgs(song, targetFile(relative, ".tgs"));
			}
			if (wantMxlFromTg) {
				writeMusicXml(song, targetFile(relative, ".tg.musicxml"));
			}
			if (wantMxlFromTgs) {
				byte[] bytes = tgsBytes;
				if (bytes == null) {
					bytes = writeTgsBytes(song);
				}
				TGSong roundTrip = readTgs(bytes, songFile.getName());
				manager.updatePreciseStart(roundTrip);
				manager.autoCompleteSilences(roundTrip);
				writeMusicXml(roundTrip, targetFile(relative, ".tgs.musicxml"));
			}
			System.out.println("OK   " + songFile.getPath());
			return new int[]{1, 0};
		} catch (Throwable throwable) {
			System.err.println("FAIL " + songFile.getPath() + ": " + describe(throwable));
			return new int[]{0, 1};
		}
	}

	private byte[] writeTgs(TGSong song, File target) throws Exception {
		byte[] bytes = writeTgsBytes(song);
		File parent = target.getParentFile();
		if (parent != null) {
			parent.mkdirs();
		}
		FileOutputStream out = new FileOutputStream(target);
		try {
			out.write(bytes);
		} finally {
			out.close();
		}
		return bytes;
	}

	private byte[] writeTgsBytes(TGSong song) throws Exception {
		java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
		TgsSongWriter writer = new TgsSongWriter();
		TGSongWriterHandle handle = new TGSongWriterHandle();
		handle.setFactory(new TGFactory());
		handle.setSong(song);
		handle.setOutputStream(buffer);
		writer.write(handle);
		return buffer.toByteArray();
	}

	private TGSong readTgs(byte[] bytes, String nameHint) throws Exception {
		TgsSongReader reader = new TgsSongReader();
		TGSongReaderHandle handle = new TGSongReaderHandle();
		handle.setFactory(new TGFactory());
		handle.setInputStream(new java.io.ByteArrayInputStream(bytes));
		reader.read(handle);
		return handle.getSong();
	}

	private void writeMusicXml(TGSong song, File target) throws Exception {
		File parent = target.getParentFile();
		if (parent != null) {
			parent.mkdirs();
		}
		MusicXMLSongWriter writer = new MusicXMLSongWriter();
		TGSongWriterHandle handle = new TGSongWriterHandle();
		handle.setSong(song);
		handle.setOutputStream(new BufferedOutputStream(new FileOutputStream(target)));
		writer.write(handle);
	}

	private TGSong readSong(File songFile) throws Exception {
		String name = songFile.getName().toLowerCase();
		List<TGSongReader> readers = readersFor(name);
		Exception lastFailure = null;
		for(TGSongReader reader : readers){
			TGSongReaderHandle handle = new TGSongReaderHandle();
			handle.setFactory(new TGFactory());
			handle.setInputStream(new FileInputStream(songFile));
			try {
				reader.read(handle);
				return handle.getSong();
			} catch (Exception e) {
				lastFailure = e;
			} finally {
				closeQuietly(handle.getInputStream());
			}
		}
		if (lastFailure != null) {
			throw lastFailure;
		}
		throw new Exception("no reader available for " + songFile);
	}

	private List<TGSongReader> readersFor(String lowerCaseName) {
		List<TGSongReader> readers = new ArrayList<TGSongReader>();
		if (lowerCaseName.endsWith(".tgs")) {
			readers.add(new TgsSongReader());
			return readers;
		}
		// newest formats first; each reader rejects foreign headers itself
		readers.add(new app.tuxguitar.io.tg.TGSongReaderImpl()); // TuxGuitar 2.0 zip format
		readers.add(new app.tuxguitar.io.tg.v15.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v13.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v12.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v11.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v10.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v09.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v08.TGSongReaderImpl());
		readers.add(new app.tuxguitar.io.tg.v07.TGSongReaderImpl());
		return readers;
	}

	private void closeQuietly(java.io.InputStream stream) {
		try {
			if (stream != null) {
				stream.close();
			}
		} catch (Throwable throwable) {
			// ignore
		}
	}

	private boolean isSongFile(File file) {
		String name = file.getName().toLowerCase();
		String[] extensions = inputExtensions.isEmpty() ? TG_EXTENSIONS : inputExtensions.toArray(new String[0]);
		for(String extension : extensions){
			if (name.endsWith("." + extension)) {
				return true;
			}
		}
		return false;
	}

	private File targetFile(String relativePath, String suffix) {
		String stem = stripExtension(relativePath);
		return new File(outputRoot, stem + suffix);
	}

	private String stripExtension(String path) {
		int dot = path.lastIndexOf('.');
		return (dot == -1) ? path : path.substring(0, dot);
	}

	private String relativize(File file, File baseDir) {
		String filePath = file.getPath();
		if (baseDir != null) {
			String basePath = baseDir.getPath();
			if (basePath.length() > 0 && filePath.startsWith(basePath)) {
				String relative = filePath.substring(basePath.length());
				while (relative.startsWith(File.separator)) {
					relative = relative.substring(File.separator.length());
				}
				return relative;
			}
		}
		return file.getName();
	}

	private File[] listSorted(File[] files) {
		if (files == null) {
			return new File[0];
		}
		List<File> list = new ArrayList<File>();
		for(File file : files){
			list.add(file);
		}
		java.util.Collections.sort(list);
		return list.toArray(new File[list.size()]);
	}

	private String describe(Throwable throwable) {
		StringBuilder sb = new StringBuilder();
		for(Throwable t = throwable ; t != null && t != t.getCause() ; t = t.getCause()){
			if (sb.length() > 0) {
				sb.append(" <- ");
			}
			String message = t.getMessage();
			sb.append((message == null || message.isEmpty()) ? t.toString() : t.getClass().getSimpleName() + ": " + message);
		}
		return sb.toString();
	}

	private static void usage() {
		System.out.println("Usage: tgsbatch [options] <source ...>");
		System.out.println("  -o, --output DIR    output root (default: ./converted)");
		System.out.println("  -R, --recursive     recurse into sub-directories");
		System.out.println("  -f, --formats LIST  comma-separated: tgs,mxltg,mxltgs");
		System.out.println("  -i, --inputs LIST   input extensions to pick up (default: tg,tgs)");
		System.out.println("  -h, --help          show this help");
	}
}