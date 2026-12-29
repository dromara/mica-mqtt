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
import org.dromara.mica.mqtt.codec.properties.IntegerProperty;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.codec.properties.MqttPropertyType;
import org.dromara.mica.mqtt.core.client.IMqttClientGlobalMessageListener;
import org.dromara.mica.mqtt.core.client.IMqttClientMessageListener;
import org.dromara.mica.mqtt.core.client.MqttClient;
import org.dromara.mica.mqtt.core.client.MqttClientCreator;
import org.dromara.mica.mqtt.core.server.MqttServer;
import org.dromara.mica.mqtt.core.server.enums.MessageType;
import org.dromara.mica.mqtt.core.server.model.Message;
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
import java.util.function.BooleanSupplier;

/**
 * {@link MqttServer#deliverLocal} 属性处理回归测试（深度审核发现 #37，P1）。
 * <ol>
 *     <li>无 MQTT 5.0 属性（properties=null，典型如 MQTT 3.1.1 publish、集群跨节点转发反序列化后的
 *         Message）必须正常投递，不得被误判为「已过期」而整条丢弃；</li>
 *     <li>空属性（NO_PROPERTIES）同样正常投递；</li>
 *     <li>真正过期的消息（Message Expiry Interval 已扣减殆尽）仍然丢弃——修复不得破坏过期语义。</li>
 * </ol>
 * <p>
 * 接收侧用 {@code globalMessageListener} 捕获：服务端注册订阅发生在发出 SUBACK 之前，
 * 若以服务端注册为同步点立即投递，PUBLISH 可能先于客户端 SUBACK 处理到达而被本地订阅表
 * 丢弃（测试竞态，非产品缺陷）。全局监听器在收到 PUBLISH 时无条件触发，与本地订阅表状态无关；
 * 服务端路由仍走真实 {@code searchSubscribe} 路径，#37 的核心语义（服务端不得丢弃）不受影响。
 *
 * @author L.cm
 */
class DeliverLocalPropertiesTest {
	private static int port;
	private static final String TOPIC = "deliver-local/props";
	private static MqttServer server;
	private static InMemoryMqttSessionManager sessionManager;
	/** subscribe() 占位监听器：服务端路由只依赖订阅记录，接收捕获走全局监听器 */
	private static final IMqttClientMessageListener NOOP_LISTENER =
		(context, topic, message, payload) -> {
		};

	@BeforeAll
	static void setUpAll() {
		sessionManager = new InMemoryMqttSessionManager(1000, 0L, 1000);
		port = findFreePort();
		server = MqttServer.create()
			.enableMqtt(port)
			.statEnable(false)
			.sessionManager(sessionManager)
			.start();
	}

	@AfterAll
	static void tearDownAll() {
		if (server != null) {
			server.stop();
		}
	}

	/**
	 * MQTT 3.1.1 形态：deliverLocal(String topic, ..., properties=null) 必须投递成功。
	 * 修复前 rewriteProperties(null) 返回 null 被误判为过期，返回 false 且订阅者收不到消息。
	 */
	@Test
	@Timeout(40)
	void nullPropertiesMessageIsDelivered() throws Exception {
		String clientId = "dl-null-props-" + System.nanoTime();
		CaptureHolder holder = new CaptureHolder();
		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_3_1_1, true, holder);

		boolean delivered = server.deliverLocal(TOPIC, "null-props-payload".getBytes(StandardCharsets.UTF_8),
			MqttQoS.QOS0, false, null);
		Assertions.assertTrue(delivered, "message without properties must be delivered, not treated as expired");
		Assertions.assertTrue(waitUntil(() -> holder.received.contains("null-props-payload")),
			"subscriber should receive the null-properties message, captured: " + holder.received);

		subscriber.stop();
	}

	/**
	 * 集群转发反序列化后的真实形态：Message.properties=null 走 deliverLocal(Message) 必须投递成功。
	 * DefaultMessageSerializer 对无属性消息的 wire round-trip 会还原为 null properties。
	 */
	@Test
	@Timeout(40)
	void deliverLocalMessageWithNullPropertiesIsDelivered() throws Exception {
		String clientId = "dl-msg-null-" + System.nanoTime();
		CaptureHolder holder = new CaptureHolder();
		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_5, true, holder);

		Message message = newMessage("msg-null-payload");
		message.setProperties(null);
		boolean delivered = server.deliverLocal(message);
		Assertions.assertTrue(delivered, "Message with null properties must be delivered");
		Assertions.assertTrue(waitUntil(() -> holder.received.contains("msg-null-payload")),
			"subscriber should receive the message, captured: " + holder.received);

		subscriber.stop();
	}

	/**
	 * MQTT 5 无属性 publish 的形态：properties=NO_PROPERTIES（空）必须投递成功。
	 */
	@Test
	@Timeout(40)
	void emptyPropertiesMessageIsDelivered() throws Exception {
		String clientId = "dl-empty-props-" + System.nanoTime();
		CaptureHolder holder = new CaptureHolder();
		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_5, true, holder);

		boolean delivered = server.deliverLocal(TOPIC, "empty-props-payload".getBytes(StandardCharsets.UTF_8),
			MqttQoS.QOS0, false, MqttProperties.NO_PROPERTIES);
		Assertions.assertTrue(delivered, "message with empty properties must be delivered");
		Assertions.assertTrue(waitUntil(() -> holder.received.contains("empty-props-payload")),
			"subscriber should receive the message, captured: " + holder.received);

		subscriber.stop();
	}

	/**
	 * 过期语义保留：Message Expiry Interval=5s 且消息已到达 10s，必须丢弃（返回 false、订阅者收不到）。
	 */
	@Test
	@Timeout(40)
	void expiredPropertiesMessageIsDropped() throws Exception {
		String clientId = "dl-expired-" + System.nanoTime();
		CaptureHolder holder = new CaptureHolder();
		MqttClient subscriber = awaitConnected(clientId, MqttVersion.MQTT_5, true, holder);

		MqttProperties properties = new MqttProperties();
		properties.add(new IntegerProperty(MqttPropertyType.MESSAGE_EXPIRY_INTERVAL, 5));
		Message message = newMessage("expired-payload");
		message.setProperties(properties);
		message.setPublishReceivedAt(System.currentTimeMillis() - 10_000L);

		boolean delivered = server.deliverLocal(message);
		Assertions.assertFalse(delivered, "expired message must be dropped");
		Assertions.assertFalse(waitUntil(() -> !holder.received.isEmpty()),
			"subscriber must not receive the expired message");

		subscriber.stop();
	}

	/**
	 * 连接、订阅并等待服务端注册订阅记录（投递前提：searchSubscribe 能命中）。
	 */
	private static MqttClient awaitConnected(String clientId, MqttVersion version, boolean cleanStart,
			CaptureHolder holder) {
		MqttClientCreator creator = MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId(clientId)
			.version(version)
			.cleanStart(cleanStart)
			.globalMessageListener(holder.listener());
		MqttClient client = creator.connectSync();
		Assertions.assertTrue(waitUntil(() -> {
			ClientChannelContext context = client.getContext();
			return context != null && context.isAccepted();
		}), "clientId:" + clientId + " should become ready after connect");
		client.subscribe(TOPIC, MqttQoS.QOS0, NOOP_LISTENER);
		Assertions.assertTrue(waitUntil(() -> !sessionManager.getSubscriptions(clientId).isEmpty()),
			"server should have registered the subscription");
		return client;
	}

	/**
	 * 全局监听器捕获器：收到 PUBLISH 即记录 payload。
	 */
	private static final class CaptureHolder {
		private final List<String> received = new CopyOnWriteArrayList<>();

		IMqttClientGlobalMessageListener listener() {
			return new IMqttClientGlobalMessageListener() {
				@Override
				public void onMessage(ChannelContext context, String topic, MqttPublishMessage message, byte[] payload) {
					received.add(new String(payload, StandardCharsets.UTF_8));
				}
			};
		}
	}

	private static Message newMessage(String payload) {
		Message message = new Message();
		message.setMessageType(MessageType.UP_STREAM);
		message.setTopic(TOPIC);
		message.setPayload(payload.getBytes(StandardCharsets.UTF_8));
		message.setQos(0);
		message.setRetain(false);
		message.setTimestamp(System.currentTimeMillis());
		return message;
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
}