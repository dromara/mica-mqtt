/*
 * Copyright (c) 2019-2029, Dreamlu 卢春梦 (596392912@qq.com & dreamlu.net).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.dromara.mica.mqtt.core.util;

import net.dreamlu.mica.net.utils.hutool.ClassUtil;
import net.dreamlu.mica.net.utils.hutool.StrUtil;
import net.dreamlu.mica.net.utils.mica.IntPair;
import org.dromara.mica.mqtt.codec.MqttCodecUtil;
import org.dromara.mica.mqtt.core.common.TopicFilterType;
import org.dromara.mica.mqtt.core.common.TopicTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.function.Function;

/**
 * Mqtt Topic 工具
 *
 * @author L.cm
 */
public final class TopicUtil {
	private static final Logger logger = LoggerFactory.getLogger(TopicUtil.class);
	public static final String TOPIC_LAYER = "/";
	public static final String TOPIC_WILDCARDS_ONE = "+";
	public static final String TOPIC_WILDCARDS_MORE = "#";

	/**
	 * 校验 topicFilter
	 *
	 * @param topicFilterList topicFilter 集合
	 */
	public static void validateTopicFilter(List<String> topicFilterList) {
		for (String topicFilter : topicFilterList) {
			validateTopicFilter(topicFilter);
		}
	}

	/**
	 * 校验 topicFilter
	 *
	 * @param topicFilter topicFilter
	 */
	public static void validateTopicFilter(String topicFilter) throws IllegalArgumentException {
		if (StrUtil.isEmpty(topicFilter)) {
			throw new IllegalArgumentException("TopicFilter is empty:" + topicFilter);
		}
		char[] topicFilterChars = topicFilter.toCharArray();
		int topicFilterLength = topicFilterChars.length;
		int topicFilterIdxEnd = topicFilterLength - 1;
		char ch;
		for (int i = 0; i < topicFilterLength; i++) {
			ch = topicFilterChars[i];
			if (Character.isWhitespace(ch)) {
				logger.warn("注意：topic:[{}] 中包含空白字符串:[{}]，请检查是否正确", topicFilter, ch);
			} else if (ch == MqttCodecUtil.TOPIC_WILDCARDS_MORE) {
				// 校验: # 必须单独占据最后一级
				validateMultiLevelWildcard(topicFilter, topicFilterChars, i, topicFilterIdxEnd);
			} else if (ch == MqttCodecUtil.TOPIC_WILDCARDS_ONE) {
				// 校验: 单独 + 是允许的，判断 + 号前一位是否为 /，如果有后一位也必须为 /
				if ((i > 0 && topicFilterChars[i - 1] != MqttCodecUtil.TOPIC_LAYER) || (i < topicFilterIdxEnd && topicFilterChars[i + 1] != MqttCodecUtil.TOPIC_LAYER)) {
					throw new IllegalArgumentException("Mqtt subscribe topicFilter illegal:" + topicFilter);
				}
			}
		}
	}

	/**
	 * 校验 topicFilter 中的多级通配符（#）位置。
	 *
	 * <p>
	 * MQTT 规范要求多级通配符必须独占最后一级：只能是 topicFilter 的首字符，
	 * 或者紧跟在层级分隔符 {@code /} 之后，并且必须是最后一个字符。
	 * </p>
	 *
	 * @param topicFilter topicFilter
	 * @param topicFilterChars topicFilter 的字符数组
	 * @param idx 多级通配符所在下标
	 * @param topicFilterIdxEnd topicFilter 的最后一个下标
	 */
	private static void validateMultiLevelWildcard(String topicFilter, char[] topicFilterChars, int idx, int topicFilterIdxEnd) {
		// 校验: # 必须单独占据最后一级
		if (idx < topicFilterIdxEnd || (idx > 0 && topicFilterChars[idx - 1] != MqttCodecUtil.TOPIC_LAYER)) {
			throw new IllegalArgumentException("Mqtt subscribe topicFilter illegal:" + topicFilter);
		}
	}

	/**
	 * 校验 topicName
	 *
	 * @param topicName topicName
	 */
	public static void validateTopicName(String topicName) throws IllegalArgumentException {
		if (MqttCodecUtil.isTopicFilter(topicName)) {
			throw new IllegalArgumentException("Topic has wildcards char [+] or [#], topicName:" + topicName);
		}
	}

	/**
	 * 解析保留消息主题， topicName
	 *
	 * @param topicName topicName
	 * @return 保留消息时间，topicName
	 */
	public static IntPair<String> retainTopicName(String topicName) {
		if (topicName.startsWith("$retain/")) {
			return getRetainTopicPair(topicName);
		} else {
			return new IntPair<>(0, topicName);
		}
	}

	/**
	 * 处理 $retain topic，注意，时间的三个含义，
	 *
	 * <p>
	 * -1： 表示topic有问题需要丢弃消息
	 * 0： 表示使用原 topic，
	 * gt 0：表示保留消息存储时间
	 * </p>
	 *
	 * @param topicName topicName
	 * @return Pair
	 */
	private static IntPair<String> getRetainTopicPair(String topicName) {
		// $retain/ 的长度
		int timeIndexBegin = 8;
		int nextLayer = topicName.indexOf(MqttCodecUtil.TOPIC_LAYER, timeIndexBegin);
		if (nextLayer == -1) {
			return new IntPair<>(-1, topicName);
		}
		int time;
		try {
			time = Integer.parseInt(topicName.substring(timeIndexBegin, nextLayer));
		} catch (NumberFormatException e) {
			time = -1;
		}
		String retainTopic = topicName.substring(nextLayer + 1);
		if (retainTopic.isEmpty()) {
			return new IntPair<>(-1, topicName);
		} else {
			return new IntPair<>(time, retainTopic);
		}
	}

	/**
	 * 判断 topicFilter topicName 是否匹配。
	 *
	 * <p>
	 * 按 {@code /} 逐层级比对：{@code +} 匹配一个层级（层级内容可以为空，如 {@code sport/+} 匹配 {@code sport/}），
	 * {@code #} 匹配当前层级及其后的所有层级（如 {@code sport/#} 匹配 {@code sport}）。
	 * </p>
	 *
	 * @param topicFilter topicFilter
	 * @param topicName   topicName
	 * @return 是否匹配
	 */
	public static boolean match(String topicFilter, String topicName) {
		char[] topicFilterChars = topicFilter.toCharArray();
		char[] topicNameChars = topicName.toCharArray();
		int topicFilterLength = topicFilterChars.length;
		int topicNameLength = topicNameChars.length;
		if (topicNameLength == 0) {
			// 空 topic 不合法（没有层级），只有空过滤器或单独的 # 可以匹配，保持历史行为
			if (topicFilterLength == 0) {
				return true;
			}
			validateTopicFilter(topicFilter);
			return topicFilterLength == 1 && topicFilterChars[0] == MqttCodecUtil.TOPIC_WILDCARDS_MORE;
		}
		int topicFilterIdx = 0;
		int topicNameIdx = 0;
		while (true) {
			if (topicFilterIdx == topicFilterLength) {
				// topicFilter 已经匹配完，topicName 也必须恰好结束（/ 结尾会多出一个空层级）
				return topicNameIdx == topicNameLength;
			}
			char ch = topicFilterChars[topicFilterIdx];
			if (ch == MqttCodecUtil.TOPIC_WILDCARDS_MORE) {
				// 校验: # 必须单独占据最后一级
				validateMultiLevelWildcard(topicFilter, topicFilterChars, topicFilterIdx, topicFilterLength - 1);
				return true;
			} else if (ch == MqttCodecUtil.TOPIC_WILDCARDS_ONE) {
				// 校验: 单独 + 是允许的，判断 + 号前一位是否为 /，如果有后一位也必须为 /
				if ((topicFilterIdx > 0 && topicFilterChars[topicFilterIdx - 1] != MqttCodecUtil.TOPIC_LAYER)
					|| (topicFilterIdx < topicFilterLength - 1 && topicFilterChars[topicFilterIdx + 1] != MqttCodecUtil.TOPIC_LAYER)) {
					throw new IllegalArgumentException("Mqtt subscribe topicFilter illegal:" + topicFilter);
				}
				// + 匹配一个层级（层级内容可以为空），topicName 直接跳到下一个层级分隔符
				while (topicNameIdx < topicNameLength && topicNameChars[topicNameIdx] != MqttCodecUtil.TOPIC_LAYER) {
					topicNameIdx++;
				}
				topicFilterIdx++;
				continue;
			}
			if (topicNameIdx == topicNameLength) {
				// topicName 已经结束，topicFilter 只剩 /# 时才匹配（如 sport/# 匹配 sport）
				return topicFilterIdx + 2 == topicFilterLength && ch == MqttCodecUtil.TOPIC_LAYER
					&& topicFilterChars[topicFilterIdx + 1] == MqttCodecUtil.TOPIC_WILDCARDS_MORE;
			}
			if (ch != topicNameChars[topicNameIdx]) {
				return false;
			}
			topicFilterIdx++;
			topicNameIdx++;
		}
	}

	/**
	 * 获取处理完成之后的 topic，需要考虑 test/${abc}123 也要替换成 test/+ 而非 test/+123
	 *
	 * @param topicTemplate topic 模板
	 * @return 获取处理完成之后的 topic
	 */
	public static String getTopicFilter(String topicTemplate) {
		// 替换 ${name} 为 +
		StringTokenizer tokenizer = new StringTokenizer(topicTemplate, TOPIC_LAYER, true);
		String token;
		StringBuilder topicFilterBuilder = new StringBuilder(topicTemplate.length());
		while (tokenizer.hasMoreTokens()) {
			token = tokenizer.nextToken();
			if (TOPIC_LAYER.equals(token)) {
				topicFilterBuilder.append(token);
			} else if (hasVariable(token)) {
				topicFilterBuilder.append(MqttCodecUtil.TOPIC_WILDCARDS_ONE);
			} else {
				topicFilterBuilder.append(token);
			}
		}
		return topicFilterBuilder.toString();
	}

	/**
	 * 获取 topicFilter 类型
	 *
	 * @param topicFilter topicFilter
	 * @return TopicFilterType
	 */
	public static TopicFilterType getTopicFilterType(String topicFilter) {
		return TopicFilterType.getType(topicFilter);
	}

	/**
	 * 判断是否含有 ${x} 这样的变量
	 *
	 * @param input input
	 * @return 是否含有变量
	 */
	public static boolean hasVariable(String input) {
		if (StrUtil.isBlank(input)) {
			return false;
		}
		int startIndex = input.indexOf("${");
		// 检查是否存在 "${"
		if (startIndex == -1) {
			return false;
		}
		int endIndex = input.indexOf('}', startIndex);
		// 检查是否同时存在 "${" 和 "}"，并且 "}" 在 "${" 之后
		return endIndex != -1 && endIndex > startIndex + 2;
	}

	/**
	 * 解析 topic 中的变量，变量的格式为 ${x}，x 为 payload 中的字段名
	 *
	 * @param topicTemplate topic 模板
	 * @param payload       payload，支持 java bean 和 Map 对象
	 * @return 解析后的 topic
	 */
	public static String resolveTopic(String topicTemplate, Object payload) {
		return resolveTopic(topicTemplate, fieldName -> ClassUtil.getFieldValue(payload, fieldName));
	}

	/**
	 * 解析 topic 中的变量，变量的格式为 ${x}，x 为 payload 中的字段名
	 *
	 * @param topicTemplate topic 模板
	 * @param topicVarFunc  topicVarFunc，topic 变量函数
	 * @return 解析后的 topic
	 */
	public static String resolveTopic(String topicTemplate, Function<String, Object> topicVarFunc) {
		if (topicVarFunc == null) {
			return topicTemplate;
		}
		// 替换变量
		StringBuilder sb = new StringBuilder((int) (topicTemplate.length() * 1.5));
		int cursor = 0;
		for (int start, end; (start = topicTemplate.indexOf("${", cursor)) != -1 && (end = topicTemplate.indexOf('}', start)) != -1; ) {
			sb.append(topicTemplate, cursor, start);
			String fieldName = topicTemplate.substring(start + 2, end);
			Object value = topicVarFunc.apply(fieldName);
			sb.append(value == null ? "" : value);
			cursor = end + 1;
		}
		if (cursor == 0) {
			return topicTemplate;
		} else {
			sb.append(topicTemplate.substring(cursor));
			return sb.toString();
		}
	}

	/**
	 * 以 / 切分 topic，空层级（首尾、连续分隔符）都保留为独立的一层。
	 * <p>
	 * 例如：{@code /test/device} -&gt; {@code ["", "test", "device"]}，
	 * {@code test/device/} -&gt; {@code ["test", "device", ""]}，
	 * {@code /} -&gt; {@code ["", ""]}（两个空层级）。
	 * <p>
	 * 空层级必须保留：否则主题 {@code /} 只切出一层，
	 * 前缀树查询与 {@link #match(String, String)} 会得到相反的匹配结果。
	 *
	 * @param topic topic
	 * @return part 数组
	 */
	public static String[] getTopicParts(String topic) {
		// 大部分 topic 层级都在 10 以内
		List<String> tokenList = new ArrayList<>(10);
		char[] topicChars = topic.toCharArray();
		int topicLength = topicChars.length;
		if (topicLength == 0) {
			// 空主题没有层级
			return new String[0];
		}
		// 前一个位置
		int prev = 0;
		for (int i = 0; i < topicLength; i++) {
			if (MqttCodecUtil.TOPIC_LAYER == topicChars[i]) {
				// 分隔符之间的内容就是一层，空内容（连续分隔符）同样保留
				tokenList.add(new String(topicChars, prev, i - prev));
				prev = i + 1;
			}
		}
		// 最后一层（末尾分隔符之后为空时也是一层）
		tokenList.add(new String(topicChars, prev, topicLength - prev));
		return tokenList.toArray(new String[0]);
	}

	/**
	 * 解析 topic 模板中的变量 例如 $SYS/brokers/${node}/clients/${clientid}/disconnected 中提取 node 和 clientid
	 *
	 * @param topicTemplate topicTemplate
	 * @param topic         topic
	 * @return 提取的变量
	 */
	public static Map<String, String> getTopicVars(String topicTemplate, String topic) {
		TopicTemplate template = new TopicTemplate(topicTemplate, getTopicFilter(topicTemplate));
		return template.getVariables(topic);
	}

}
