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

import net.dreamlu.mica.net.client.ClientChannelContext;
import net.dreamlu.mica.net.core.ChannelContext;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.MqttVersion;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.properties.MqttPropertyType;
import org.dromara.mica.mqtt.core.client.MqttClient;
import org.dromara.mica.mqtt.core.client.MqttClientCreator;
import org.dromara.mica.mqtt.core.server.MqttServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * 保留消息回归测试：
 * <ol>
 *     <li>{@code $retain/{ttl}/{topic}} 前缀解析后带真实 TTL，短保留消息到期后不再补发；</li>
 *     <li>保留消息按当前订阅的 QoS 下发（发布 QoS2、订阅 QoS0 只收 QoS0）；</li>
 *     <li>下行 PUBLISH 回带本次命中的 Subscription Identifier。</li>
 * </ol>
 */
class RetainMessageOptionsTest {

	private static int port;
	private static MqttServer server;

	@BeforeAll
	static void setUpAll() {
		port = findFreePort();
		server = MqttServer.create()
			.enableMqtt(port)
			.statEnable(false)
			.start();
	}

	@AfterAll
	static void tearDownAll() {
		if (server != null) {
			server.stop();
		}
	}

	/**
	 * 短保留消息到期后不再补发，普通保留消息仍然保留。
	 */
	@Test
	@Timeout(60)
	void retainTopicPrefix_carriesRealTtl() throws Exception {
		MqttClient publisher = awaitConnected("retain-pub-" + System.nanoTime(), MqttVersion.MQTT_5);
		publisher.publish("$retain/1/retain/ttl", "short-lived".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1, true);
		publisher.publish("retain/permanent", "forever".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1, true);
		Thread.sleep(300);

		// 超过 1 秒有效期后，短保留消息应已过期
		Thread.sleep(2300);

		CountDownLatch ttlLatch = new CountDownLatch(1);
		CountDownLatch permanentLatch = new CountDownLatch(1);
		MqttClient subscriber = awaitConnected("retain-sub-" + System.nanoTime(), MqttVersion.MQTT_5);
		subscriber.subscribe("retain/ttl", MqttQoS.QOS1, (context, topic, message, payload) -> ttlLatch.countDown());
		subscriber.subscribe("retain/permanent", MqttQoS.QOS1, (context, topic, message, payload) -> permanentLatch.countDown());

		Assertions.assertTrue(permanentLatch.await(10, TimeUnit.SECONDS),
			"permanent retained message should be delivered on subscribe");
		Assertions.assertFalse(ttlLatch.await(2, TimeUnit.SECONDS),
			"expired retained message should not be delivered");

		publisher.stop();
		subscriber.stop();
	}

	/**
	 * 保留消息按订阅 QoS 下发：发布 QoS2、订阅 QoS0 只收到 QoS0。
	 */
	@Test
	@Timeout(60)
	void retainedMessage_isDowngradedToSubscriptionQos() throws Exception {
		MqttClient publisher = awaitConnected("retain-qos-pub-" + System.nanoTime(), MqttVersion.MQTT_5);
		publisher.publish("retain/qos", "qos2-payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS2, true);
		Thread.sleep(300);

		AtomicReference<MqttPublishMessage> received = new AtomicReference<>();
		CountDownLatch latch = new CountDownLatch(1);
		MqttClient subscriber = awaitConnected("retain-qos-sub-" + System.nanoTime(), MqttVersion.MQTT_5);
		subscriber.subscribe("retain/qos", MqttQoS.QOS0, (context, topic, message, payload) -> {
			received.set(message);
			latch.countDown();
		});

		Assertions.assertTrue(latch.await(10, TimeUnit.SECONDS), "retained message should be delivered on subscribe");
		Assertions.assertNotNull(received.get());
		Assertions.assertEquals(MqttQoS.QOS0, received.get().fixedHeader().qosLevel(),
			"retained message must be downgraded to the subscription QoS");

		publisher.stop();
		subscriber.stop();
	}

	/**
	 * MQTT 5 下行 PUBLISH 回带本次命中的 Subscription Identifier。
	 */
	@Test
	@Timeout(60)
	void downstreamPublish_carriesSubscriptionIdentifier() throws Exception {
		MqttClient publisher = awaitConnected("sub-id-pub-" + System.nanoTime(), MqttVersion.MQTT_5);
		MqttClient subscriber = awaitConnected("sub-id-sub-" + System.nanoTime(), MqttVersion.MQTT_5);

		AtomicReference<Integer> subscriptionId = new AtomicReference<>();
		CountDownLatch latch = new CountDownLatch(1);
		subscriber.subscribe("sub/id/topic", MqttQoS.QOS1, (context, topic, message, payload) -> {
			subscriptionId.set(message.variableHeader().properties()
				.getPropertyValue(MqttPropertyType.SUBSCRIPTION_IDENTIFIER));
			latch.countDown();
		});
		Thread.sleep(300);

		publisher.publish("sub/id/topic", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1, false);

		Assertions.assertTrue(latch.await(10, TimeUnit.SECONDS), "message should be delivered");
		Assertions.assertNotNull(subscriptionId.get(),
			"downstream PUBLISH should carry the matched Subscription Identifier");

		publisher.stop();
		subscriber.stop();
	}

	private static MqttClient awaitConnected(String clientId, MqttVersion version) {
		MqttClientCreator creator = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId)
			.version(version);
		MqttClient client = creator.connectSync();
		Assertions.assertTrue(waitUntil(() -> {
			ClientChannelContext context = client.getContext();
			return context != null && context.isAccepted();
		}), "clientId:" + clientId + " should become ready after connect");
		return client;
	}

	private static int findFreePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		} catch (IOException e) {
			throw new IllegalStateException("failed to allocate a free port for test", e);
		}
	}

	private static boolean waitUntil(BooleanSupplier condition) {
		long deadline = System.currentTimeMillis() + 5000L;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return true;
			}
			try {
				Thread.sleep(50);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
		return condition.getAsBoolean();
	}
}
