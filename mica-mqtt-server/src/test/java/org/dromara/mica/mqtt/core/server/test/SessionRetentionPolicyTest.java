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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 会话保留期限的协议化回归测试（spec 3.1.2.11.2 / 3.1.2.11.4）：
 * <ol>
 *     <li>MQTT 3.1.1：Clean Session = false 即持久会话，默认空闲上限 0 表示永久保留；</li>
 *     <li>MQTT 5.0：未声明 Session Expiry Interval 时按 0 处理，连接关闭后会话即结束；</li>
 *     <li>MQTT 5.0：声明了 Session Expiry Interval 时，断开后按该时长保留会话与订阅。</li>
 * </ol>
 *
 * @author L.cm
 */
class SessionRetentionPolicyTest {
	private static int port;
	private static final String TOPIC = "retention/session";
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
			.enablePersistentSession(true)
			.start();
	}

	@AfterAll
	static void tearDownAll() {
		if (server != null) {
			server.stop();
		}
	}

	/**
	 * MQTT 3.1.1：Clean Session = false 时会话与订阅在断开后保留，
	 * 重连（同样 Clean Session = false）无需重新订阅即可继续收消息。
	 */
	@Test
	@Timeout(40)
	void v311CleanSessionFalseKeepsSessionAfterDisconnect() throws Exception {
		String clientId = "v311-" + System.nanoTime();
		List<String> received = new CopyOnWriteArrayList<>();
		CountDownLatch receivedLatch = new CountDownLatch(1);

		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_3_1_1, false, null);
		subscriber.subscribe(TOPIC, MqttQoS.QOS1, new IMqttClientMessageListener() {
			@Override
			public void onMessage(ChannelContext context, String topic, MqttPublishMessage message, byte[] payload) {
				received.add(new String(payload, StandardCharsets.UTF_8));
				receivedLatch.countDown();
			}
		});
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(clientId).isEmpty()),
			"server should have registered the subscription");
		subscriber.disconnect();

		Assertions.assertTrue(waitUntil(() -> sessionManager.isPersistentSession(clientId)),
			"3.1.1 clean session=false must stay persistent after disconnect");
		Assertions.assertTrue(sessionManager.hasSession(clientId),
			"3.1.1 persistent session should survive disconnect");
		Assertions.assertFalse(sessionManager.getSubscriptions(clientId).isEmpty(),
			"3.1.1 persistent session should keep its subscriptions");

		// 同 clientId 重连：不重新订阅也应恢复订阅。
		// 重连的是新客户端实例，没有订阅回调，用全局监听器接收消息。
		MqttClient reconnected = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId)
			.version(MqttVersion.MQTT_3_1_1)
			.cleanStart(false)
			.globalMessageListener((context, topic, message, payload) -> {
				received.add(new String(payload, StandardCharsets.UTF_8));
				receivedLatch.countDown();
			})
			.connectSync();
		Assertions.assertTrue(waitUntil(() -> {
			ClientChannelContext reconnectedContext = reconnected.getContext();
			return reconnectedContext != null && reconnectedContext.isAccepted();
		}), "reconnected client should become ready");
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(clientId).isEmpty()),
			"reconnected session should keep the previous subscriptions");
		MqttClient publisher = awaitConnected("publisher-" + System.nanoTime(), MqttVersion.MQTT_5, true, null);
		publisher.publish(new MqttPublishBuilder()
			.topicName(TOPIC)
			.payload("after-reconnect".getBytes(StandardCharsets.UTF_8))
			.qos(MqttQoS.QOS1));
		Assertions.assertTrue(receivedLatch.await(10, TimeUnit.SECONDS),
			"reconnected 3.1.1 session should receive messages without re-subscribing");
		Assertions.assertEquals("after-reconnect", received.get(0));

		publisher.stop();
		reconnected.stop();
	}

	/**
	 * MQTT 5.0：未声明 Session Expiry Interval 时按 0 处理（spec 3.1.2.11.2），
	 * 连接关闭后会话即结束，订阅不再保留。
	 */
	@Test
	@Timeout(40)
	void mqtt5WithoutSessionExpiryEndsSessionOnDisconnect() throws Exception {
		String clientId = "mqtt5-no-expiry-" + System.nanoTime();

		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_5, false, null);
		subscriber.subscribe(TOPIC, MqttQoS.QOS1, new IMqttClientMessageListener() {
			@Override
			public void onMessage(ChannelContext context, String topic, MqttPublishMessage message, byte[] payload) {
			}
		});
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(clientId).isEmpty()),
			"server should have registered the subscription");
		subscriber.disconnect();

		Assertions.assertTrue(waitUntil(() -> !sessionManager.hasSession(clientId)),
			"mqtt5 session without session expiry must end when the connection closes");
		Assertions.assertFalse(sessionManager.isPersistentSession(clientId),
			"mqtt5 session without session expiry must not be persistent");
	}

	/**
	 * MQTT 5.0：声明了 Session Expiry Interval 时，断开后按该时长保留会话与订阅。
	 */
	@Test
	@Timeout(40)
	void mqtt5WithSessionExpiryKeepsSessionAfterDisconnect() throws Exception {
		String clientId = "mqtt5-with-expiry-" + System.nanoTime();

		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_5, false, 60);
		subscriber.subscribe(TOPIC, MqttQoS.QOS1, new IMqttClientMessageListener() {
			@Override
			public void onMessage(ChannelContext context, String topic, MqttPublishMessage message, byte[] payload) {
			}
		});
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(clientId).isEmpty()),
			"server should have registered the subscription");
		subscriber.disconnect();

		Assertions.assertTrue(waitUntil(() -> sessionManager.isPersistentSession(clientId)),
			"mqtt5 session with session expiry must stay persistent after disconnect");
		Assertions.assertTrue(sessionManager.hasSession(clientId),
			"mqtt5 persistent session should survive disconnect");
		Assertions.assertFalse(sessionManager.getSubscriptions(clientId).isEmpty(),
			"mqtt5 persistent session should keep its subscriptions");
		Assertions.assertEquals(60, sessionManager.getSessionExpiryInterval(clientId),
			"session expiry interval should be kept as declared");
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

	/**
	 * 建立连接并等待连接真正就绪。
	 */
	private static MqttClient awaitConnected(String clientId, MqttVersion version, boolean cleanStart, Integer sessionExpirySecs) {
		MqttClientCreator creator = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId)
			.version(version)
			.cleanStart(cleanStart);
		if (sessionExpirySecs != null) {
			creator.sessionExpiryIntervalSecs(sessionExpirySecs);
		}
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
