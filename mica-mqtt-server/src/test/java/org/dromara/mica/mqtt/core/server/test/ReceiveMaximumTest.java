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
import org.dromara.mica.mqtt.codec.properties.IntegerProperty;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.codec.properties.MqttPropertyType;
import org.dromara.mica.mqtt.core.client.MqttClient;
import org.dromara.mica.mqtt.core.client.MqttClientCreator;
import org.dromara.mica.mqtt.core.client.IMqttClientGlobalMessageListener;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.server.MqttServer;
import org.dromara.mica.mqtt.core.server.model.PublishBacklogEntry;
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * 下行窗口（Receive Maximum）回归测试：
 * <ol>
 *     <li>额度按"当前连接已发出、尚未确认"计算，恢复与实时投递共用同一份额度；</li>
 *     <li>在线积压队列有上限，满额时明确拒绝；</li>
 *     <li>会话恢复回放离线消息时遵守新连接的下行窗口。</li>
 * </ol>
 */
class ReceiveMaximumTest {

	private static int port;
	private static MqttServer server;
	private static InMemoryMqttSessionManager sessionManager;
	private static final String CLIENT_ID = "window-client";
	private static final String TOPIC = "window/topic";

	@BeforeAll
	static void setUpAll() {
		sessionManager = new InMemoryMqttSessionManager(1000, 0L, 1000, 100);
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
	 * 额度口径：旧会话记录不占用新连接的额度，续发时重新占用。
	 */
	@Test
	void quota_isReleasedOnResumeAndReacquiredOnResend() {
		InMemoryMqttSessionManager manager = new InMemoryMqttSessionManager();
		manager.setClientReceiveMaximum("c1", 1);

		Assertions.assertTrue(manager.tryAddPendingPublish("c1", 1, pendingPublish(1)));
		Assertions.assertEquals(1, manager.getPendingPublishQuotaCount("c1"));
		// 窗口已满：第二条拿不到额度
		Assertions.assertFalse(manager.tryAddPendingPublish("c1", 2, pendingPublish(2)));

		// 会话恢复：旧连接的在途记录解除额度占用
		manager.resetPendingPublishQuota("c1");
		Assertions.assertEquals(0, manager.getPendingPublishQuotaCount("c1"));
		// 在途记录本身还在
		Assertions.assertEquals(1, manager.getPendingPublishCount("c1"));

		// 续发重新占用额度，仍然只有一格
		Assertions.assertTrue(manager.tryAddPendingPublish("c1", 2, pendingPublish(2)));
		Assertions.assertEquals(1, manager.getPendingPublishQuotaCount("c1"));
	}

	/**
	 * 在线积压队列有上限：满额后明确拒绝，不再无限堆积。
	 */
	@Test
	void backlog_isBounded() {
		InMemoryMqttSessionManager manager = new InMemoryMqttSessionManager(1000, 0L, 1000, 2);
		PublishBacklogEntry entry = new PublishBacklogEntry("t", "p".getBytes(StandardCharsets.UTF_8),
			MqttQoS.QOS1, 1, false, null);

		Assertions.assertTrue(manager.tryAddPendingPublishBacklog("c1", entry));
		Assertions.assertTrue(manager.tryAddPendingPublishBacklog("c1", entry));
		Assertions.assertFalse(manager.tryAddPendingPublishBacklog("c1", entry));
		Assertions.assertEquals(2, manager.getPendingPublishBacklogSize("c1"));
	}

	/**
	 * 会话恢复：离线消息按新连接的下行窗口回放。
	 * <p>
	 * 客户端声明 Receive Maximum=1，离线队列 3 条 QoS1 消息，
	 * 重连后逐条下发（每次只允许一条在途），最终 3 条全部收到。
	 */
	@Test
	@Timeout(60)
	void resumeReplay_respectsReceiveMaximum() throws Exception {
		String clientId = CLIENT_ID + "-" + System.nanoTime();
		List<String> received = new CopyOnWriteArrayList<>();
		// 服务端发送顺序以 packetId 递增为准：客户端监听器经多线程 mqttExecutor 异步派发，
		// received 的写入顺序不保证等于线路到达顺序（Linux 高负载下实测会乱序）。
		// 记录 (packetId -> payload)，断言前按 packetId 排序，才能稳定检验服务端回放的 FIFO 契约。
		Map<Integer, String> payloadByPacketId = new ConcurrentHashMap<>();
		CountDownLatch allReceived = new CountDownLatch(3);

		MqttClient subscriber = awaitConnected(clientId, true, 1, 3600);
		subscriber.subscribe(TOPIC, MqttQoS.QOS1, (context, topic, message, payload) -> {
			received.add(new String(payload, StandardCharsets.UTF_8));
			allReceived.countDown();
		});
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(clientId).isEmpty()),
			"server should have registered the subscription");
		subscriber.disconnect();
		Thread.sleep(500);

		MqttClient publisher = awaitConnected("pub-" + System.nanoTime(), true, null, null);
		for (int i = 1; i <= 3; i++) {
			publisher.publish(new MqttPublishBuilder()
				.topicName(TOPIC)
				.payload(("msg-" + i).getBytes(StandardCharsets.UTF_8))
				.qos(MqttQoS.QOS1));
		}
		Assertions.assertTrue(waitUntil(() -> sessionManager.getOfflineMessageCount(clientId) == 3),
			"three offline messages should be queued, actual: "
				+ sessionManager.getOfflineMessageCount(clientId));
		publisher.stop();

		// 重连（Clean Start=false，恢复原会话），采样下行在途数
		AtomicInteger maxInflight = new AtomicInteger();
		Thread sampler = new Thread(() -> {
			while (!Thread.currentThread().isInterrupted()) {
				int inflight = sessionManager.getPendingPublishQuotaCount(clientId);
				maxInflight.accumulateAndGet(inflight, Math::max);
				try {
					Thread.sleep(1L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		});
		sampler.setDaemon(true);
		sampler.start();

		MqttClient reconnected = awaitConnected(clientId, false, 1, 3600,
			(context, topic, message, payload) -> {
				received.add(new String(payload, StandardCharsets.UTF_8));
				payloadByPacketId.put(message.variableHeader().packetId(),
					new String(payload, StandardCharsets.UTF_8));
				allReceived.countDown();
			});
		Assertions.assertTrue(allReceived.await(20, TimeUnit.SECONDS),
			"reconnected session should receive all queued messages");
		sampler.interrupt();

		Assertions.assertEquals(3, received.size());
		List<String> sendOrder = payloadByPacketId.entrySet().stream()
			.sorted(Map.Entry.comparingByKey())
			.map(Map.Entry::getValue)
			.collect(Collectors.toList());
		Assertions.assertEquals(java.util.Arrays.asList("msg-1", "msg-2", "msg-3"), sendOrder,
			"offline replay must send messages in FIFO order (packetId ascending = server send order), captured: "
				+ payloadByPacketId);
		Assertions.assertTrue(maxInflight.get() <= 1,
			"downstream in-flight must not exceed the client Receive Maximum, actual: " + maxInflight.get());
		Assertions.assertTrue(waitUntil(() -> sessionManager.getOfflineMessageCount(clientId) == 0),
			"offline queue should be drained after replay");

		reconnected.stop();
	}

	private static MqttPendingPublish pendingPublish(int packetId) {
		return new MqttPendingPublish(MqttPublishMessage.builder()
			.topicName("window/topic")
			.payload("p".getBytes(StandardCharsets.UTF_8))
			.qos(MqttQoS.QOS1)
			.messageId(packetId)
			.build(), MqttQoS.QOS1);
	}

	/**
	 * 建立连接并等待连接真正就绪。
	 */
	private static MqttClient awaitConnected(String clientId, boolean cleanStart, Integer receiveMaximum,
											  Integer sessionExpirySecs) {
		return awaitConnected(clientId, cleanStart, receiveMaximum, sessionExpirySecs, null);
	}

	private static MqttClient awaitConnected(String clientId, boolean cleanStart, Integer receiveMaximum,
											  Integer sessionExpirySecs,
											  IMqttClientGlobalMessageListener globalListener) {
		MqttClientCreator creator = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId)
			.version(MqttVersion.MQTT_5)
			.cleanStart(cleanStart);
		if (receiveMaximum != null) {
			MqttProperties properties = new MqttProperties();
			properties.add(new IntegerProperty(MqttPropertyType.RECEIVE_MAXIMUM, receiveMaximum));
			creator.properties(properties);
		}
		if (sessionExpirySecs != null) {
			creator.sessionExpiryIntervalSecs(sessionExpirySecs);
		}
		if (globalListener != null) {
			creator.globalMessageListener(globalListener);
		}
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
