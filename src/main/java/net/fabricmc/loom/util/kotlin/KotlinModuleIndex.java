/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2026 FabricMC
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

package net.fabricmc.loom.util.kotlin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;
import org.jspecify.annotations.Nullable;

/**
 * 按 jvm_module.proto 的位置关系处理 JVM 文件索引.
 * 拆分还会在非 Kotlin 工程中执行，
 * 因此这里仅依赖 protobuf。版本头、严格标志、注解和其他模块字段保留原始字节。
 */
public final class KotlinModuleIndex {
	private final byte[] metadata;
	private final List<Part> parts;

	public record Part(String logicalPackage, String owner, @Nullable String facade) {
		public Part {
			checkOwner(owner);

			if (facade != null) {
				checkOwner(facade);

				if (owner.equals(facade) || !packageName(owner).equals(packageName(facade))) {
					throw new IllegalArgumentException("Kotlin 多文件门面位置错误：" + owner + " -> " + facade);
				}
			}
		}

		private static void checkOwner(String name) {
			if (name.isEmpty() || name.contains(".") || name.contains("\\") || name.contains(":")
					|| name.startsWith("/") || name.contains("//") || name.endsWith("/")) {
				throw new IllegalArgumentException("非法 Kotlin 模块宿主：" + name);
			}
		}
	}

	private KotlinModuleIndex(byte[] metadata, List<Part> parts) {
		this.metadata = metadata;
		this.parts = List.copyOf(parts);
	}

	public List<Part> parts() {
		return parts;
	}

	public static KotlinModuleIndex read(byte[] bytes) throws IOException {
		final ByteBuffer header = ByteBuffer.wrap(bytes);

		if (bytes.length < 12) {
			throw new IOException("Kotlin 模块版本头损坏");
		}

		final int count = header.getInt();

		if (count < 2 || count > header.remaining() / Integer.BYTES) {
			throw new IOException("Kotlin 模块版本长度非法：" + count);
		}

		final int major = header.getInt();
		final int minor = header.getInt();
		final int flags = major > 1 || major == 1 && minor >= 4 ? 1 : 0;
		final int size = (count + 1 + flags) * Integer.BYTES;
		final CodedInputStream input = CodedInputStream.newInstance(bytes);
		input.skipRawBytes(size);
		final ByteArrayOutputStream metadata = new ByteArrayOutputStream();
		metadata.write(bytes, 0, size);
		final List<byte[]> rows = new ArrayList<>();
		final List<String> packages = new ArrayList<>();

		while (!input.isAtEnd()) {
			final int start = input.getTotalBytesRead();
			final int tag = input.readTag();
			final int field = WireFormat.getTagFieldNumber(tag);

			if (field == 1 || field == 3) {
				requireBytes(tag);

				if (field == 1) {
					rows.add(input.readByteArray());
				} else {
					packages.add(input.readStringRequireUtf8());
				}
			} else {
				if (!input.skipField(tag)) {
					throw new IOException("Kotlin 模块字段错误：" + tag);
				}

				metadata.write(bytes, start, input.getTotalBytesRead() - start);
			}
		}

		final List<Part> parts = new ArrayList<>();
		final Set<String> owners = new HashSet<>();

		for (byte[] row : rows) {
			readPackage(CodedInputStream.newInstance(row), packages, parts);
		}

		for (Part part : parts) {
			if (!owners.add(part.owner())) {
				throw new IOException("Kotlin 模块宿主重复：" + part.owner());
			}
		}

		return new KotlinModuleIndex(metadata.toByteArray(), parts);
	}

	private static void requireBytes(int tag) throws IOException {
		if (WireFormat.getTagWireType(tag) != WireFormat.WIRETYPE_LENGTH_DELIMITED) {
			throw new IOException("Kotlin 模块名称或消息格式错误：" + tag);
		}
	}

	private static void readPackage(CodedInputStream input, List<String> packages, List<Part> result) throws IOException {
		String logical = null;
		final List<String> local = new ArrayList<>();
		final List<String> other = new ArrayList<>();
		final List<String> facades = new ArrayList<>();
		final List<Integer> localIds = new ArrayList<>();
		final List<Integer> otherIds = new ArrayList<>();
		final List<Integer> packageIds = new ArrayList<>();

		while (!input.isAtEnd()) {
			final int tag = input.readTag();
			final int field = WireFormat.getTagFieldNumber(tag);

			switch (field) {
			case 1 -> {
				requireBytes(tag);

				if (logical != null) {
					throw new IOException("Kotlin 模块重复声明逻辑包");
				}

				logical = input.readStringRequireUtf8();
			}
			case 2, 4, 5 -> {
				requireBytes(tag);
				final String name = input.readStringRequireUtf8();

				if (name.isEmpty() || name.contains("/") || name.contains(".")) {
					throw new IOException("Kotlin 模块短名错误：" + name);
				}

				(field == 2 ? local : field == 4 ? facades : other).add(name);
			}
			case 3, 6, 7 -> {
				final List<Integer> ids = field == 3 ? localIds : field == 6 ? packageIds : otherIds;

				if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_VARINT) {
					ids.add(readId(input));
				} else {
					requireBytes(tag);
					final int limit = input.pushLimit(readId(input));

					while (!input.isAtEnd()) {
						ids.add(readId(input));
					}

					input.popLimit(limit);
				}
			}
			default -> throw new IOException("Kotlin 模块含无法保留的包索引字段：" + field);
			}
		}

		if (logical == null || localIds.size() > local.size() || otherIds.size() > other.size()
				|| packageIds.size() > other.size() || other.isEmpty() != packageIds.isEmpty()) {
			throw new IOException("Kotlin 模块包或门面编号不完整：" + logical);
		}

		for (int i = 0; i < local.size(); i++) {
			result.add(part(logical, logical, local.get(i), localIds, facades, i));
		}

		for (int i = 0; i < other.size(); i++) {
			// 序列尾部连续相同的包号可以省略。
			final int id = packageIds.get(Math.min(i, packageIds.size() - 1));

			if (id >= packages.size()) {
				throw new IOException("Kotlin 模块 JVM 包号越界：" + id);
			}

			result.add(part(logical, packages.get(id), other.get(i), otherIds, facades, i));
		}
	}

	private static int readId(CodedInputStream input) throws IOException {
		final long value = input.readUInt64();

		if (value < 0 || value > Integer.MAX_VALUE) {
			throw new IOException("Kotlin 模块索引编号非法：" + value);
		}

		return (int) value;
	}

	private static Part part(String logical, String physical, String name, List<Integer> ids, List<String> facades, int index) throws IOException {
		final String prefix = physical.isEmpty() ? "" : physical.replace('.', '/') + "/";
		final int id = index < ids.size() ? ids.get(index) : 0;

		if (id > facades.size()) {
			throw new IOException("Kotlin 模块门面编号越界：" + id);
		}

		return new Part(logical, prefix + name, id == 0 ? null : prefix + facades.get(id - 1));
	}

	/** 同一逻辑包内分别写两组 JVM 宿主，单文件的门面号为零，不得使后续行左移. */
	public byte[] write(List<Part> selected) throws IOException {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		bytes.write(metadata);
		final CodedOutputStream output = CodedOutputStream.newInstance(bytes);
		final Map<String, List<Part>> groups = new TreeMap<>();
		final Map<String, Integer> packages = new LinkedHashMap<>();

		for (Part part : selected) {
			groups.computeIfAbsent(part.logicalPackage(), ignored -> new ArrayList<>()).add(part);
		}

		for (Map.Entry<String, List<Part>> group : groups.entrySet()) {
			final ByteArrayOutputStream row = new ByteArrayOutputStream();
			final CodedOutputStream fields = CodedOutputStream.newInstance(row);
			final Map<String, Integer> facades = new LinkedHashMap<>();
			fields.writeString(1, group.getKey());

			for (Part part : group.getValue()) {
				final String physical = packageName(part.owner());
				final boolean local = group.getKey().equals(physical);
				fields.writeString(local ? 2 : 5, simpleName(part.owner()));

				if (!local) {
					fields.writeUInt32(6, packages.computeIfAbsent(physical, ignored -> packages.size()));
				}

				final String facade = part.facade();
				final int id = facade == null ? 0 : facades.computeIfAbsent(simpleName(facade), ignored -> facades.size() + 1);
				fields.writeUInt32(local ? 3 : 7, id);
			}

			for (String facade : facades.keySet()) {
				fields.writeString(4, facade);
			}

			fields.flush();
			output.writeByteArray(1, row.toByteArray());
		}

		for (String pkg : packages.keySet()) {
			output.writeString(3, pkg);
		}

		output.flush();
		final byte[] result = bytes.toByteArray();
		final List<Part> actual = read(result).parts();

		if (actual.size() != selected.size() || !new HashSet<>(actual).equals(new HashSet<>(selected))) {
			throw new IOException("Kotlin 模块写回后归属发生变化");
		}

		return result;
	}

	private static String packageName(String owner) {
		final int index = owner.lastIndexOf('/');
		return index < 0 ? "" : owner.substring(0, index).replace('/', '.');
	}

	private static String simpleName(String owner) {
		return owner.substring(owner.lastIndexOf('/') + 1);
	}
}
