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
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.message.builder.MqttPublishBuilder;
import org.dromara.mica.mqtt.core.client.IMqttClientMessageListener;
import org.dromara.mica.mqtt.core.client.MqttClient;
import org.dromara.mica.mqtt.core.client.MqttClientCreator;
import org.dromara.mica.mqtt.core.server.MqttServer;
import org.dromara.mica.mqtt.core.server.session.InMemoryMqttSessionManager;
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
import java.util.function.BooleanSupplier;

/**
 * 发布鉴权回归测试：被拒绝的 QoS 2 发布不能绕过权限校验投递出去。
 * <p>
 * 服务端拒绝发布时会回 PUBREC（MQTT 5.0 带 NOT_AUTHORIZED）。
 * 客户端若继续补发 PUBREL，服务端不能因为"存在在途记录"就把消息投递给订阅者。
 *
 * @author L.cm
 */
class PublishPermissionQoS2Test {
	private static int port;
	private static final String TOPIC = "permission/denied";
	private static MqttServer server;
	private static InMemoryMqttSessionManager sessionManager;

	@BeforeAll
	static void setUpAll() {
		sessionManager = new InMemoryMqttSessionManager(1000, 0L, 1000);
		port = findFreePort();
		server = MqttServer.create()
			.enableMqtt(port)
			.statEnable(false)
			.sessionManager(sessionManager)
			// 拒绝所有发布
			.publishPermission((context, clientId, topic, qos, isRetain) -> false)
			.start();
	}

	@AfterAll
	static void tearDownAll() {
		if (server != null) {
			server.stop();
		}
	}

	@Test
	@Timeout(40)
	void qos2RejectedPublishMustNotBeDelivered() throws Exception {
		CountDownLatch delivered = new CountDownLatch(1);
		String subscriberId = "subscriber-" + System.nanoTime();

		MqttClient subscriber = awaitConnected(subscriberId);
		subscriber.subscribe(TOPIC, MqttQoS.QOS1, new IMqttClientMessageListener() {
			@Override
			public void onMessage(ChannelContext context, String topic, MqttPublishMessage message, byte[] payload) {
				delivered.countDown();
			}
		});
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(subscriberId).isEmpty()),
			"server should have registered the subscription");

		MqttClient publisher = awaitConnected("publisher-" + System.nanoTime());
		publisher.publish(new MqttPublishBuilder()
			.topicName(TOPIC)
			.payload("should-be-denied".getBytes(StandardCharsets.UTF_8))
			.qos(MqttQoS.QOS2));

		// QoS 2 的完整交换（PUBLISH → PUBREC → PUBREL → PUBCOMP）需要一点时间
		Assertions.assertFalse(delivered.await(5, TimeUnit.SECONDS),
			"a rejected QoS 2 publish must never be delivered to subscribers");

		publisher.stop();
		subscriber.stop();
	}

	/**
	 * 向操作系统申请一个当前空闲的端口，避免写死端口与并行用例 / 本机已占用端口冲突。
	 */
	private static int findFreePort() {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		} catch (IOException e) {
			throw new IllegalStateException("failed to allocate a free port for test", e);
		}
	}

	private static MqttClient awaitConnected(String clientId) {
		MqttClientCreator creator = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId);
		MqttClient client = creator.connectSync();
		Assertions.assertTrue(waitUntil(() -> {
			ClientChannelContext context = client.getContext();
			return context != null && context.isAccepted();
		}), "clientId:" + clientId + " should become ready after connect");
		return client;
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
