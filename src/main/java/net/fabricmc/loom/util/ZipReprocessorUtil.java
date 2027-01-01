/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2016-2021 FabricMC
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package net.fabricmc.loom.util;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Calendar;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.gradle.api.tasks.bundling.ZipEntryCompression;
import org.intellij.lang.annotations.MagicConstant;

import net.fabricmc.loom.util.cache.AtomicFiles;

public class ZipReprocessorUtil {
	private ZipReprocessorUtil() { }

	private static final String META_INF = "META-INF/";
	// ZIP 表头由许多很小的写操作组成。一个归档只用一个写缓冲，不改变条目内容或压缩级别。
	private static final int ZIP_WRITE_BUFFER = 64 * 1024;

	// See https://docs.oracle.com/en/java/javase/20/docs/specs/jar/jar.html#signed-jar-file
	public static boolean isSpecialFile(String zipEntryName) {
		if (!zipEntryName.startsWith(META_INF)) {
			return false;
		}

		String[] parts = zipEntryName.split("/");

		if (parts.length != 2) {
			return false;
		}

		return parts[1].startsWith("SIG-")
				|| parts[1].endsWith(".SF")
				|| parts[1].endsWith(".DSA")
				|| parts[1].endsWith(".RSA")
				|| parts[1].endsWith(".EC");
	}

	private static int specialOrdering(String name1, String name2) {
		if (name1.equals(name2)) {
			return 0;
		} else if (name1.equals(Constants.Manifest.PATH)) {
			return -1;
		} else if (name2.equals(Constants.Manifest.PATH)) {
			return 1;
		}

		boolean isName1Special = isSpecialFile(name1);
		boolean isName2Special = isSpecialFile(name2);

		if (isName1Special && isName2Special) {
			return name1.compareTo(name2);
		} else if (isName1Special) {
			return -1;
		} else if (isName2Special) {
			return 1;
		}

		return name1.compareTo(name2);
	}

	public static void reprocessZip(Path file, boolean reproducibleFileOrder, boolean preserveFileTimestamps) throws IOException {
		reprocessZip(file, reproducibleFileOrder, preserveFileTimestamps, ZipEntryCompression.DEFLATED);
	}

	/**
	 * 归一化时间戳与条目顺序，但**逐条沿用原压缩方法**.
	 *
	 * <p>与 {@link #reprocessZip(Path, boolean, boolean)} 的区别：后者把整包统一按一种压缩方式重写
	 * （{@code DEFLATED}），会把原本 {@code STORED} 的条目（目录项、预压缩资源）也改成压缩存储。
	 * 对 Minecraft jar 这类混合条目产物，那会改变产物的字节结构，属于不必要的副作用——
	 * 归一化的目的只是让「同输入产出同字节」，不需要也不应该动压缩方式。
	 *
	 * <p>用于需要可复现、但必须原样保留条目存储形式的场景（如 remapMinecraft* 的产物）。
	 */
	public static void reprocessZipPreservingCompression(Path file, boolean reproducibleFileOrder) throws IOException {
		final Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

		try (var zipFile = new ZipFile(file.toFile());
				var fileOutputStream = new BufferedOutputStream(Files.newOutputStream(tempFile), ZIP_WRITE_BUFFER)) {
			final ZipEntry[] entries;

			if (reproducibleFileOrder) {
				entries = zipFile.stream()
						.sorted(Comparator.comparing(ZipEntry::getName, ZipReprocessorUtil::specialOrdering))
						.toArray(ZipEntry[]::new);
			} else {
				entries = zipFile.stream()
						.toArray(ZipEntry[]::new);
			}

			try (var zipOutputStream = new ZipOutputStream(fileOutputStream)) {
				for (ZipEntry entry : entries) {
					// 沿用原条目的压缩方法：STORED 保持 STORED，DEFLATED 保持 DEFLATED
					final boolean stored = entry.getMethod() == ZipEntry.STORED;
					final ZipEntry newEntry = new ZipEntry(entry.getName());
					setConstantFileTime(newEntry);
					newEntry.setMethod(stored ? ZipEntry.STORED : ZipEntry.DEFLATED);

					copyArchiveEntry(zipFile, entry, zipOutputStream, newEntry);
				}
			}
		}

		AtomicFiles.move(tempFile, file);
	}

	public static void reprocessZip(Path file, boolean reproducibleFileOrder, boolean preserveFileTimestamps, ZipEntryCompression zipEntryCompression) throws IOException {
		final Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

		try (var zipFile = new ZipFile(file.toFile());
				var fileOutputStream = new BufferedOutputStream(Files.newOutputStream(tempFile), ZIP_WRITE_BUFFER)) {
			ZipEntry[] entries;

			if (reproducibleFileOrder) {
				entries = zipFile.stream()
						.sorted(Comparator.comparing(ZipEntry::getName, ZipReprocessorUtil::specialOrdering))
						.toArray(ZipEntry[]::new);
			} else {
				entries = zipFile.stream()
						.toArray(ZipEntry[]::new);
			}

			try (var zipOutputStream = new ZipOutputStream(fileOutputStream)) {
				zipOutputStream.setMethod(zipOutputStreamCompressionMethod(zipEntryCompression));

				for (ZipEntry entry : entries) {
					ZipEntry newEntry = entry;

					if (!preserveFileTimestamps) {
						newEntry = new ZipEntry(entry.getName());
						setConstantFileTime(newEntry);
					}

					newEntry.setMethod(zipEntryCompressionMethod(zipEntryCompression));

					copyArchiveEntry(zipFile, entry, zipOutputStream, newEntry);
				}
			}
		}

		// 原子落位：目标 jar 可能正被并发读方持有，用 AtomicFiles 走 ATOMIC_MOVE 并在 Windows 的共享冲突上退避重试
		AtomicFiles.move(tempFile, file);
	}

	/**
	 * Transforms a single entry in a zip file, preserving the existing entry order.
	 * The transformed entry is written with a constant time stamp to ensure reproducibility.
	 * This method should only be used when a reproducible output is required, use {@link ZipUtils#transform(Path, java.util.Map)} normally.
	 *
	 * @throws IllegalArgumentException if the zip file does not contain the specified entry
	 */
	public static void transformZipEntry(Path file, String path, ZipUtils.UnsafeUnaryOperator<byte[]> transformer) throws IOException {
		final Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

		try (var zipFile = new ZipFile(file.toFile());
				var fileOutputStream = new BufferedOutputStream(Files.newOutputStream(tempFile), ZIP_WRITE_BUFFER)) {
			ZipEntry[] entries = zipFile.stream().toArray(ZipEntry[]::new);
			boolean found = false;

			try (var zipOutputStream = new ZipOutputStream(fileOutputStream)) {
				for (ZipEntry entry : entries) {
					if (entry.getName().equals(path)) {
						found = true;
						final byte[] transformed;

						try (InputStream input = zipFile.getInputStream(entry)) {
							transformed = transformer.apply(input.readAllBytes());
						}

						var newEntry = new ZipEntry(path);
						setConstantFileTime(newEntry);
						copyZipEntry(zipOutputStream, newEntry, new ByteArrayInputStream(transformed));
					} else {
						copyArchiveEntry(zipFile, entry, zipOutputStream, entry);
					}
				}
			}

			if (!found) {
				throw new IllegalArgumentException("Zip file (%s) does not contain entry (%s)".formatted(file.getFileName().toString(), path));
			}
		}

		// 原子落位：目标 jar 可能正被并发读方持有，用 AtomicFiles 走 ATOMIC_MOVE 并在 Windows 的共享冲突上退避重试
		AtomicFiles.move(tempFile, file);
	}

	/**
	 * Appends an entry to a zip file, persevering the existing entry order and time stamps.
	 * The new entry is added with a constant time stamp to ensure reproducibility.
	 * This method should only be used when a reproducible output is required, use {@link ZipUtils#add(Path, String, byte[])} normally.
	 */
	public static void appendZipEntry(Path file, String path, byte[] data) throws IOException {
		appendZipEntry(file, path, new ByteArrayInputStream(data));
	}

	/**
	 * Appends an entry to a zip file, persevering the existing entry order and time stamps.
	 * The new entry is added with a constant time stamp to ensure reproducibility.
	 * This method should only be used when a reproducible output is required, use {@link ZipUtils#add(Path, String, byte[])} normally.
	 */
	public static void appendZipEntry(Path file, String path, InputStream data) throws IOException {
		final Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

		try (var zipFile = new ZipFile(file.toFile());
				var fileOutputStream = new BufferedOutputStream(Files.newOutputStream(tempFile), ZIP_WRITE_BUFFER)) {
			ZipEntry[] entries = zipFile.stream().toArray(ZipEntry[]::new);

			try (var zipOutputStream = new ZipOutputStream(fileOutputStream)) {
				// Copy existing entries
				for (ZipEntry entry : entries) {
					if (entry.getName().equals(path)) {
						throw new IllegalArgumentException("Zip file (%s) already contains entry (%s)".formatted(file.getFileName().toString(), path));
					}

					copyArchiveEntry(zipFile, entry, zipOutputStream, entry);
				}

				// Append the new entry
				var entry = new ZipEntry(path);
				setConstantFileTime(entry);
				copyZipEntry(zipOutputStream, entry, data);
			}
		}

		// 原子落位：目标 jar 可能正被并发读方持有，用 AtomicFiles 走 ATOMIC_MOVE 并在 Windows 的共享冲突上退避重试
		AtomicFiles.move(tempFile, file);
	}

	/**
	 * Appends files to a zip file, preserving the existing entry order and time stamps.
	 * The new entries are appended in map iteration order with constant time stamps to ensure reproducibility.
	 * This method should only be used when a reproducible output is required, use {@link ZipUtils#add(Path, Iterable)} normally.
	 */
	public static void appendZipEntries(Path file, Map<String, Path> paths) throws IOException {
		if (paths.isEmpty()) {
			return;
		}

		final Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

		try (var zipFile = new ZipFile(file.toFile());
				var fileOutputStream = new BufferedOutputStream(Files.newOutputStream(tempFile), ZIP_WRITE_BUFFER)) {
			ZipEntry[] entries = zipFile.stream().toArray(ZipEntry[]::new);

			try (var zipOutputStream = new ZipOutputStream(fileOutputStream)) {
				for (ZipEntry entry : entries) {
					if (paths.containsKey(entry.getName())) {
						throw new IllegalArgumentException("Zip file (%s) already contains entry (%s)".formatted(file.getFileName().toString(), entry.getName()));
					}

					copyArchiveEntry(zipFile, entry, zipOutputStream, entry);
				}

				for (Map.Entry<String, Path> path : paths.entrySet()) {
					var entry = new ZipEntry(path.getKey());
					setConstantFileTime(entry);

					try (var inputStream = Files.newInputStream(path.getValue())) {
						copyZipEntry(zipOutputStream, entry, inputStream);
					}
				}
			}
		}

		// 原子落位：目标 jar 可能正被并发读方持有，用 AtomicFiles 走 ATOMIC_MOVE 并在 Windows 的共享冲突上退避重试
		AtomicFiles.move(tempFile, file);
	}

	private static void copyZipEntry(ZipOutputStream zipOutputStream, ZipEntry entry, InputStream inputStream) throws IOException {
		zipOutputStream.putNextEntry(entry);
		inputStream.transferTo(zipOutputStream);
		zipOutputStream.closeEntry();
	}

	private static void copyArchiveEntry(ZipFile source, ZipEntry original, ZipOutputStream output, ZipEntry target) throws IOException {
		// 未改写条目的大小与 CRC 已在中央目录中，STORED 写出时仍由 closeEntry 验证。
		// 每条读完立即归还解压器，不能等整个 Minecraft 归档关闭才回收。
		try (InputStream input = source.getInputStream(original)) {
			if (target.getMethod() == ZipEntry.STORED) {
				target.setCrc(original.getCrc());
				target.setSize(original.getSize());
				target.setCompressedSize(original.getSize());
			}

			copyZipEntry(output, target, input);
		}
	}

	private static void setConstantFileTime(ZipEntry entry) {
		// See https://github.com/openjdk/jdk/blob/master/test/jdk/java/util/zip/ZipFile/ZipEntryTimeBounds.java
		entry.setTime(new GregorianCalendar(1980, Calendar.JANUARY, 1, 0, 0, 0).getTimeInMillis());
	}

	@MagicConstant(valuesFromClass = ZipOutputStream.class)
	private static int zipOutputStreamCompressionMethod(ZipEntryCompression compression) {
		return switch (compression) {
		case STORED -> ZipOutputStream.STORED;
		case DEFLATED -> ZipOutputStream.DEFLATED;
		};
	}

	@MagicConstant(valuesFromClass = ZipEntry.class)
	private static int zipEntryCompressionMethod(ZipEntryCompression compression) {
		return switch (compression) {
		case STORED -> ZipEntry.STORED;
		case DEFLATED -> ZipEntry.DEFLATED;
		};
	}
}
