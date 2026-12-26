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

package org.dromara.mica.mqtt.core.server.test;

import org.dromara.mica.mqtt.core.common.TopicFilter;
import org.dromara.mica.mqtt.core.server.model.Subscribe;
import org.dromara.mica.mqtt.core.server.session.TrieTopicManager;
import org.dromara.mica.mqtt.core.util.TopicUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 订阅匹配回归测试：
 * <ol>
 *     <li>主题分层保留首尾空层级，工具函数与前缀树查询结论一致；</li>
 *     <li>同一过滤器重复订阅时新选项整体覆盖旧选项；</li>
 *     <li>匹配时直接带出 Subscription Identifier。</li>
 * </ol>
 */
class TopicHierarchyTest {

	@Test
	void topicParts_keepEmptyLevels() {
		Assertions.assertArrayEquals(new String[]{"", ""}, TopicUtil.getTopicParts("/"));
		Assertions.assertArrayEquals(new String[]{"", "test"}, TopicUtil.getTopicParts("/test"));
		Assertions.assertArrayEquals(new String[]{"test", ""}, TopicUtil.getTopicParts("test/"));
		Assertions.assertArrayEquals(new String[]{"test", "", "x"}, TopicUtil.getTopicParts("test//x"));
		Assertions.assertArrayEquals(new String[]{"test"}, TopicUtil.getTopicParts("test"));
	}

	@Test
	void rootTopic_matchesOnlyMultiLevelFilters() {
		TrieTopicManager manager = new TrieTopicManager();
		manager.addSubscribe(new TopicFilter("+"), "single", 0, false, false, 0);
		manager.addSubscribe(new TopicFilter("+/+"), "double", 0, false, false, 0);
		manager.addSubscribe(new TopicFilter("/+"), "leading", 0, false, false, 0);
		manager.addSubscribe(new TopicFilter("+/"), "trailing", 0, false, false, 0);

		Set<String> matched = manager.searchSubscribe("/").stream()
			.map(Subscribe::getClientId)
			.collect(Collectors.toSet());
		// 单层 + 不匹配 "/"（"/" 是两个空层级），其余都匹配
		Assertions.assertFalse(matched.contains("single"));
		Assertions.assertTrue(matched.contains("double"));
		Assertions.assertTrue(matched.contains("leading"));
		Assertions.assertTrue(matched.contains("trailing"));

		// 前缀树结论与工具函数保持一致
		Assertions.assertFalse(TopicUtil.match("+", "/"));
		Assertions.assertTrue(TopicUtil.match("+/+", "/"));
		Assertions.assertTrue(TopicUtil.match("/+", "/"));
		Assertions.assertTrue(TopicUtil.match("+/", "/"));
	}

	@Test
	void consecutiveEmptyLevelsMatchConsistently() {
		TrieTopicManager manager = new TrieTopicManager();
		manager.addSubscribe(new TopicFilter("a/+/c"), "plus", 0, false, false, 0);
		manager.addSubscribe(new TopicFilter("a//c"), "empty", 0, false, false, 0);

		Set<String> matched = manager.searchSubscribe("a//c").stream()
			.map(Subscribe::getClientId)
			.collect(Collectors.toSet());
		// "+" 匹配一个层级（可以为空），因此 a/+/c 命中 a//c
		Assertions.assertTrue(matched.contains("plus"));
		Assertions.assertTrue(matched.contains("empty"));
		Assertions.assertTrue(TopicUtil.match("a/+/c", "a//c"));
		Assertions.assertTrue(TopicUtil.match("a//c", "a//c"));
	}

	@Test
	void duplicateSubscribe_overwritesOptions() {
		TrieTopicManager manager = new TrieTopicManager();
		Assertions.assertTrue(manager.addSubscribe(new TopicFilter("test/+"), "c1", 1, false, false, 0));
		Assertions.assertFalse(manager.addSubscribe(new TopicFilter("test/+"), "c1", 0, true, true, 2));

		List<Subscribe> subscriptions = manager.getSubscriptions("c1");
		Assertions.assertEquals(1, subscriptions.size());
		Subscribe subscribe = subscriptions.get(0);
		// 覆盖语义：QoS 降级要生效，布尔选项以最新一次为准
		Assertions.assertEquals(0, subscribe.getMqttQoS());
		Assertions.assertTrue(subscribe.isNoLocal());
		Assertions.assertTrue(subscribe.isRetainAsPublished());
		Assertions.assertEquals(2, subscribe.getRetainHandling());
	}

	@Test
	void searchSubscribe_carriesSubscriptionId() {
		TrieTopicManager manager = new TrieTopicManager();
		manager.addSubscribe(new TopicFilter("test/+"), "c1", 1, false, false, 0, 77);

		List<Subscribe> subscriptions = manager.searchSubscribe("test/value");
		Assertions.assertEquals(1, subscriptions.size());
		Assertions.assertEquals(77, subscriptions.get(0).getSubscriptionId());
	}

	@Test
	void searchSubscribe_carriesSharedSubscriptionId() {
		TrieTopicManager manager = new TrieTopicManager();
		manager.addSubscribe(new TopicFilter("$share/group1/test/+"), "c1", 1, false, false, 0, 88);

		List<Subscribe> subscriptions = manager.searchSubscribe("test/value");
		Assertions.assertEquals(1, subscriptions.size());
		Assertions.assertEquals(88, subscriptions.get(0).getSubscriptionId());
	}

	@Test
	void searchSubscribe_withoutSubscriptionId() {
		TrieTopicManager manager = new TrieTopicManager();
		manager.addSubscribe(new TopicFilter("test/+"), "c1", 1, false, false, 0);

		List<Subscribe> subscriptions = manager.searchSubscribe("test/value");
		Assertions.assertEquals(1, subscriptions.size());
		Assertions.assertEquals(0, subscriptions.get(0).getSubscriptionId());
	}
}
