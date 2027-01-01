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

package net.fabricmc.loom.util.cache;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.gradle.api.logging.Logger;
import org.gradle.api.logging.Logging;
import org.jspecify.annotations.Nullable;

import net.fabricmc.loom.util.AttributeHelper;
import net.fabricmc.loom.util.Checksum;
import net.fabricmc.loom.util.FileSystemUtil;

/**
 * 「这件（批）产物已经由**这批输入**生成过」的判据：把生成时的输入指纹记在产物上，下次开工前比一遍.
 *
 * <h2>解决的是什么问题</h2>
 * 流水线里有一批任务的产物落在跨项目共享目录（{@code <userCache>/<mcVersion>/}）。对其中一个项目来说，
 * 产物是「本项目从来没生产过的文件」，因此 Gradle 的 up-to-date 判定与构建缓存都帮不上忙
 * （对它们而言是 unknown output）——每个新项目首次构建都要把这些产物从头重算一遍，
 * 哪怕它们就完好地躺在盘上。本类提供的判据是这些任务 action 的**前置判据**：输入没变且产物完好时直接返回。
 *
 * <h2>为什么不能只看「文件存在」</h2>
 * 判据失效的方向是不对称的：多算一次只是慢，而「误判可复用」会拿陈旧产物一路传给后续环节，
 * 形成「标记是新的、内容是旧的」的静默损坏。所以判据必须能**证明输入没变**，而不只是证明产物在场。
 *
 * <h2>判据的三层</h2>
 * <ol>
 *   <li><b>产物齐备且完好</b>：交给 {@link JarReusability#isReusable(Path)}——与共享缓存其余就绪判据
 *       同一把尺子（能作为 zip 打开且至少一个条目）。一批里有任何一个产物不完好即整体重跑。</li>
 *   <li><b>产出规则未换代</b>：{@code recipe} 是调用方给的产出规则身份（形如 {@code merge-jars/v1}）。
 *       产出**实现**变了而输入没变也绝不能复用，这一层靠纪律而非校验守住：
 *       <b>改了产出规则就必须递增自己那个 recipe 的版本号</b>。</li>
 *   <li><b>输入与产物都没变</b>：每个文件的名称、大小和内容摘要都必须与记录一致。</li>
 * </ol>
 *
 * <h2>文件元数据只用于快速判定不匹配</h2>
 * 大小不同可以直接拒绝复用。大小、修改时间和文件标识相同却不能证明内容相同：快速替换可能复用
 * 同一个 inode 和时间戳，原位写入也可能保持原时间戳。因此只要大小相同，就核对输入和产物的
 * {@code SHA-256}，不按时间戳或文件标识跳过。字节相同但只刷新过 mtime 的文件仍可复用。
 * 记录保留原格式，已经记录的摘要可以继续验证。只有执行期任务实际开工并找到可复用候选时才走这条
 * 判据，不影响 Gradle 直接判最新的路径。
 *
 * <h2>标记存在哪里</h2>
 * 用 {@link AttributeHelper}（{@code LoomHash} / {@code ETag} / {@code loom-target} 的同一套载体）：
 * 支持的平台上写用户扩展属性，不支持时自动退化为同目录 {@code <jar>.<属性名>.att} 旁车文件。
 * 两种形态都跟着产物走，因此跨进程、跨 daemon、跨项目都读得到。标记写在**锚点产物**上
 * （一批产物里的第一个，通常是消费侧最先读的那件）。
 *
 * <h2>与原子发布的关系</h2>
 * 本类只写「标记」这层元数据，从不删改产物内容，也从不就地重写：
 * <ul>
 *   <li>{@link #isReusable} 全程只读（不删、不改、不创建）；</li>
 *   <li>{@link #record} 必须在全部产物内容已经完整落位之后调用（即 {@link AtomicFiles#publish}
 *       与 {@code AtomicFiles.move} 都返回之后）。内容先原子落位、标记后落位，中断只会留下
 *       「有内容、没标记」的产物 → 下次判为不可复用并重算，方向是安全的。</li>
 * </ul>
 * 首次写入扩展属性可能影响文件的修改时间，因此不重复写入相同标记。
 */
public final class ArtifactReuse {
	/**
	 * 诊断日志.
	 *
	 * <p>与 {@link JarReusability} 同样取 LIFECYCLE 级别：Gradle 默认控制台级别就是 LIFECYCLE，
	 * 用 INFO 写的诊断在默认构建里等于不存在。
	 */
	private static final Logger LOGGER = Logging.getLogger("loom_artifactReuse");

	/**
	 * 记在产物上的属性名.
	 *
	 * <p>与 {@code LoomHash}（抽取产物）、{@code ETag}（下载产物）、{@code loom-target}（mod 产物）并列，
	 * 是同一套「产物自述身份」机制里的又一个键，互不覆盖。
	 */
	private static final String ATTRIBUTE_KEY = "loom-artifact-inputs";

	/**
	 * 标记的格式版本.
	 *
	 * <p>标记的字段组成或语义一旦变化就递增它：旧标记随即整体判为不可复用，不需要人工清理共享目录。
	 */
	private static final String FORMAT = "loom-artifact-inputs-v1";

	/** 记录内的行分隔符：文件名里不可能出现换行，用它分段最不容易与内容撞. */
	private static final String NEWLINE = "\n";

	/** 记录内的字段分隔符. */
	private static final String FIELD = "|";

	private static final String RECIPE_ROW = "recipe";
	private static final String OUTPUT_ROW = "output";
	private static final String INPUT_ROW = "input";

	private ArtifactReuse() {
	}

	/** {@return 由有序的布尔值、字符串、空值和列表生成的规则标识，标记中只保存参数摘要}. */
	public static String semanticRecipe(String baseRecipe, Object... fields) {
		final StringBuilder descriptor = new StringBuilder();
		appendField(descriptor, baseRecipe);

		for (Object field : fields) {
			appendField(descriptor, field);
		}

		return baseRecipe + "#" + Checksum.of(descriptor.toString()).sha256().hex();
	}

	// 列表逐项编码，避免单个参数 "a, b" 和两个参数 "a"、"b" 的字符串表示相同。
	private static void appendField(StringBuilder descriptor, @Nullable Object field) {
		if (field == null) {
			descriptor.append('N');
		} else if (field instanceof Boolean flag) {
			descriptor.append(flag ? 'T' : 'F');
		} else if (field instanceof String value) {
			descriptor.append('S').append(value.length()).append(':').append(value);
		} else if (field instanceof List<?> list) {
			descriptor.append('L').append(list.size()).append(':');

			for (Object item : list) {
				appendField(descriptor, item);
			}
		} else {
			throw new IllegalArgumentException("不支持的产出规则字段类型：" + field.getClass());
		}
	}

	/**
	 * {@return 这（批）产物是否可以原样复用（输入没变 + 产物齐备且完好）}.
	 *
	 * <p>所有「不可信」都归到 {@code false}，由调用方照常执行生产：任一产物缺失、损坏或被截断、锚点上没有标记、
	 * 标记格式不认识、{@code recipe} 已换代、产物大小/内容与记录不符、输入数量或顺序变了、任一输入的摘要对不上。
	 * 判 {@code true} 只在**全部**证据都指向「就是这一批」时成立。
	 *
	 * <p>本方法只读：不删、不改、不创建任何文件。除「本 JVM 之后再也打不开该路径」这一条
	 * （{@link FileSystemUtil.UnrecoverableZipException}，与 {@link JarReusability} 一致地向上抛，
	 * 否则上层会陷入「重建 → 仍然打不开」的循环）外，任何异常都归到 {@code false}。
	 *
	 * @param anchor 标记所在的产物；必须属于 {@code outputs}
	 * @param recipe 产出规则的身份（形如 {@code merge-jars/v1}）；规则变了要递增版本号
	 * @param outputs 本次生产会写出的全部产物
	 * @param inputs 生成本批产物所依赖的全部输入；顺序必须与 {@link #record} 时一致
	 */
	public static boolean isReusable(Path anchor, String recipe, List<Path> outputs, List<Path> inputs) {
		requireAnchor(anchor, outputs);
		return checkSafely(anchor, recipe, outputs, inputs, false);
	}

	/**
	 * 仅供持有生产锁的双产物修复使用，不能把返回值当作整批命中.
	 * 主产物完整且与原输入、规则一致时，允许单独重建第二件，成功后调用方仍需登记整批产物。
	 */
	public static boolean canRetainPrimary(Path primary, String recipe, Path secondary, List<Path> inputs) {
		return checkSafely(primary, recipe, List.of(primary, secondary), inputs, true);
	}

	private static boolean checkSafely(Path anchor, String recipe, List<Path> outputs, List<Path> inputs, boolean primaryOnly) {
		try {
			return check(anchor, recipe, outputs, inputs, primaryOnly);
		} catch (FileSystemUtil.UnrecoverableZipException e) {
			// 与 JarReusability 同一处置：吞掉只会让上层「重建 → 仍然打不开」地空转，应当尽早暴露
			throw e;
		} catch (IOException | RuntimeException e) {
			// 判据是纯粹的优化：任何读不动的情形都退回「照常执行」，绝不把诊断信息的读取失败变成构建失败
			LOGGER.debug("无法完成复用判定，按「需要重新生成」处理：{}", anchor, e);
			return false;
		}
	}

	/**
	 * 把「这（批）产物由这批输入生成」记到锚点产物上，供下次 {@link #isReusable} 判定.
	 *
	 * <p>**必须在全部产物内容已经完整落位之后调用**（{@link AtomicFiles#publish} 与 {@code AtomicFiles.move}
	 * 都返回之后）。顺序反过来的话，中断会让标记先就位、内容后缺席，下一次构建就会把一批残缺产物判为可复用。
	 *
	 * <p>只写标记（用户扩展属性或旁车文件），不改产物内容。标记写不进去时应当让它抛出来：
	 * 那样下次仍会重算（方向安全），但用户需要知道共享目录不可写。
	 *
	 * @param anchor 标记写到哪件产物上；必须属于 {@code outputs}
	 * @param recipe 产出规则的身份；与 {@link #isReusable} 传入的必须逐字相同
	 * @param outputs 本次生产写出的全部产物
	 * @param inputs 生成本批产物所依赖的全部输入；顺序参与指纹，两次调用必须一致
	 * @throws IOException 读不到产物或输入的元数据、或标记写不进去时
	 */
	public static void record(Path anchor, String recipe, List<Path> outputs, List<Path> inputs) throws IOException {
		recordRows(anchor, recipe, outputs, inputRows(inputs));
	}

	/** 在生产前后核对输入，防止把旧产物登记到并发替换后的新输入名下. */
	public static void produceAndRecord(Path anchor, String recipe, List<Path> outputs, List<Path> inputs, Producer producer) throws Exception {
		requireAnchor(anchor, outputs);
		final String before = inputRows(inputs);
		producer.produce();

		if (!before.equals(inputRows(inputs))) {
			throw new IOException("生产期间输入发生变化，无法登记复用标记：" + anchor);
		}

		recordRows(anchor, recipe, outputs, before);
	}

	/** 负责完整发布本批产物的操作. */
	@FunctionalInterface
	public interface Producer {
		void produce() throws Exception;
	}

	private static String inputRows(List<Path> inputs) throws IOException {
		final StringBuilder rows = new StringBuilder();

		for (Path input : inputs) {
			appendRow(rows, INPUT_ROW, input);
		}

		return rows.toString();
	}

	private static void recordRows(Path anchor, String recipe, List<Path> outputs, String rows) throws IOException {
		requireAnchor(anchor, outputs);
		final StringBuilder builder = new StringBuilder(FORMAT).append(NEWLINE)
				.append(RECIPE_ROW).append(FIELD).append(recipe);

		for (Path output : outputs) {
			appendRow(builder, OUTPUT_ROW, output);
		}

		final String value = builder.append(rows).toString();

		try {
			if (AttributeHelper.readAttribute(anchor, ATTRIBUTE_KEY).filter(value::equals).isPresent()) {
				return;
			}
		} catch (IOException e) {
			LOGGER.debug("无法读取旧标记，重新写入：{}", anchor, e);
		}

		AttributeHelper.writeAttribute(anchor, ATTRIBUTE_KEY, value);
	}

	/**
	 * 播报「复用已有产物、跳过重算」.
	 *
	 * <p>这行日志是本次优化的唯一观测点：没有它，「任务跑了但什么都没干」看起来与「任务根本没被调度」
	 * 一模一样。级别取 LIFECYCLE（Gradle 默认可见），与 {@link JarReusability} 播报「不可复用」的级别对称。
	 *
	 * @param anchor 被复用的锚点产物
	 * @param recipe 产出规则的身份
	 */
	public static void reportReused(Path anchor, String recipe) {
		LOGGER.lifecycle("复用已有产物，跳过重算：{}（{}；输入指纹、产物完好性与大小均未变）",
				anchor.getFileName(), recipe);
	}

	private static void requireAnchor(Path anchor, List<Path> outputs) {
		for (Path output : outputs) {
			if (output.equals(anchor)) {
				return;
			}
		}

		throw new IllegalArgumentException("锚点产物不在产物列表里：%s".formatted(anchor));
	}

	private static boolean check(Path anchor, String recipe, List<Path> outputs, List<Path> inputs, boolean primaryOnly) throws IOException {
		// 第一层：产物齐备且完好。不能只判存在——共享缓存里的产物会被中断的就地写留下 0 字节或截断文件
		final List<Path> reusable = primaryOnly ? List.of(anchor) : outputs;

		for (Path output : reusable) {
			if (!JarReusability.isReusable(output)) {
				return false;
			}
		}

		final Recorded recorded = read(anchor);

		if (recorded == null) {
			// 没有标记、或标记读不出来：可能是旧版 loom 写的产物、也可能是标记落位前被中断。
			// 两种情形都只能重算——把来源不明的产物当成自己的，正是本判据要杜绝的事
			return false;
		}

		if (!recipe.equals(recorded.recipe())) {
			return false;
		}

		if (primaryOnly && (recorded.outputs().size() != 2 || !nameOf(outputs.get(1)).equals(recorded.outputs().get(1).name()))) {
			return false;
		}

		final List<RecordedFile> expected = primaryOnly ? recorded.outputs().subList(0, 1) : recorded.outputs();
		return filesMatch(expected, reusable) && filesMatch(recorded.inputs(), inputs);
	}

	/** {@return 逐个确认名称、大小和内容摘要与记录一致}. */
	private static boolean filesMatch(List<RecordedFile> recorded, List<Path> files) throws IOException {
		if (recorded.size() != files.size()) {
			// 集合本身变了（例如某条支线多了一个参考 jar）：记录描述的不是这一批。
			return false;
		}

		for (int i = 0; i < files.size(); i++) {
			final Path file = files.get(i);
			final RecordedFile entry = recorded.get(i);

			if (!nameOf(file).equals(entry.name()) || Files.size(file) != entry.size()) {
				return false;
			}

			// 同大小的文件也可能是另一份字节，不能据此跳过摘要；mtime/fileKey 不参与判定。
			if (!Checksum.of(file).sha256().hex().equals(entry.sha256())) {
				return false;
			}
		}

		return true;
	}

	private static void appendRow(StringBuilder builder, String row, Path file) throws IOException {
		builder.append(NEWLINE)
				.append(row).append(FIELD)
				.append(nameOf(file)).append(FIELD)
				.append(Files.size(file)).append(FIELD)
				// mtime/fileKey 只用于格式兼容的占位字段，不参与复用判定；记录它们会让
				// 写入标记本身改变产物 mtime，导致同一标记每次都变化。
				.append(0).append(FIELD)
				.append(FIELD)
				.append(Checksum.of(file).sha256().hex());
	}

	/** {@return 锚点上记录的输入指纹；缺失、读不出或格式不认识时为 {@code null}} */
	private static @Nullable Recorded read(Path anchor) {
		final String raw;

		try {
			raw = AttributeHelper.readAttribute(anchor, ATTRIBUTE_KEY).orElse(null);
		} catch (IOException | RuntimeException e) {
			// 属性读不出来（不支持用户属性、权限、损坏）一律按「没有标记」处理：宁可重算一次，
			// 也不能因为读诊断信息的失败而打断整个构建
			return null;
		}

		return raw == null ? null : parse(raw.strip());
	}

	/** {@return 解析出的记录；格式不认识时返回 {@code null}（调用方据此判不可复用）} */
	private static @Nullable Recorded parse(String raw) {
		final String[] lines = raw.split(NEWLINE);

		if (lines.length < 2 || !FORMAT.equals(lines[0])) {
			return null;
		}

		String recipe = null;
		final List<RecordedFile> outputs = new ArrayList<>();
		final List<RecordedFile> inputs = new ArrayList<>();

		for (int i = 1; i < lines.length; i++) {
			final String[] fields = lines[i].split(Pattern.quote(FIELD), -1);

			if (RECIPE_ROW.equals(fields[0]) && fields.length == 2) {
				recipe = fields[1];
			} else if ((OUTPUT_ROW.equals(fields[0]) || INPUT_ROW.equals(fields[0])) && fields.length == 6) {
				final RecordedFile entry = parseFile(fields);

				if (entry == null) {
					return null;
				}

				(OUTPUT_ROW.equals(fields[0]) ? outputs : inputs).add(entry);
			} else {
				// 出现未知行或字段数不符：这份标记是别的格式（或写坏了），一个字段都不能信
				return null;
			}
		}

		if (recipe == null || outputs.isEmpty()) {
			return null;
		}

		return new Recorded(recipe, List.copyOf(outputs), List.copyOf(inputs));
	}

	private static @Nullable RecordedFile parseFile(String[] fields) {
		final Long size = parseLong(fields[2]);
		final Long lastModified = parseLong(fields[3]);

		if (size == null || lastModified == null) {
			return null;
		}

		return new RecordedFile(fields[1], size, fields[5]);
	}

	private static @Nullable Long parseLong(String value) {
		try {
			return Long.parseLong(value);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static String nameOf(Path path) {
		final Path name = path.getFileName();
		return name == null ? path.toString() : name.toString();
	}

	/** 一个产物或输入在记录里的那一行. */
	private record RecordedFile(String name, long size, String sha256) {
	}

	/** 一件锚点产物上记录下来的「由谁生成」. */
	private record Recorded(String recipe, List<RecordedFile> outputs, List<RecordedFile> inputs) {
	}
}
