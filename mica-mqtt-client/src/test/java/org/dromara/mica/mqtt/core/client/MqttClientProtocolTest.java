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

package org.dromara.mica.mqtt.core.client;

import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.MqttVersion;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 客户端协议回归测试：PUBREC 原因码、上行接收上限、会话恢复续传、主动断开后重连、确认前取消订阅。
 *
 * @author L.cm
 */
class MqttClientProtocolTest {

	private static final int TYPE_CONNECT = 0x10;
	private static final int TYPE_CONNACK = 0x20;
	private static final int TYPE_PUBLISH = 0x30;
	private static final int TYPE_PUBACK = 0x40;
	private static final int TYPE_PUBREC = 0x50;
	private static final int TYPE_PUBREL = 0x60;
	private static final int TYPE_SUBSCRIBE = 0x80;
	private static final int TYPE_SUBACK = 0x90;
	private static final int TYPE_UNSUBSCRIBE = 0xA0;

	/**
	 * PUBREC 失败原因码时不得进入 PUBREL 阶段，并释放上行额度。
	 */
	@Test
	void pubRecErrorShouldNotSendPubRelAndShouldReleaseQuota() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.mqtt5(1));
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_5, true);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive CONNECT");

			client.publish("/q12", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS2);
			byte[] publish = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(publish, "client should send QoS2 PUBLISH");
			int packetId = publishPacketId(publish);

			// 服务端回复失败的 PUBREC（0x80 未指明的错误）
			broker.write(pubReply(TYPE_PUBREC, packetId, (byte) 0x80));

			Assertions.assertNull(broker.pollPacket(TYPE_PUBREL, 800),
				"client must not send PUBREL when PUBREC reason code is an error");

			// 额度已释放：新的 QoS1 消息可以立即发出（窗口上限为 1）
			client.publish("/q12", "again".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1);
			byte[] second = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(second,
				"client must release the receive maximum quota after a failed PUBREC");
		} finally {
			stop(client);
			broker.close();
		}
	}

	/**
	 * PUBREC 成功原因码（含 0x10 无匹配订阅者）时发送合法的 PUBREL：只带包号，不复用 PUBREC 的原因码。
	 */
	@Test
	void pubRecSuccessShouldSendLegalPubRel() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.mqtt5(null));
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_5, true);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive CONNECT");

			client.publish("/q12", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS2);
			byte[] publish = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(publish, "client should send QoS2 PUBLISH");
			int packetId = publishPacketId(publish);

			// 0x10 在 PUBREC 中属于成功码，客户端应继续进入 PUBREL 阶段
			broker.write(pubReply(TYPE_PUBREC, packetId, (byte) 0x10));

			byte[] pubRel = broker.awaitPacket(TYPE_PUBREL, 3_000);
			Assertions.assertNotNull(pubRel, "client should send PUBREL after a successful PUBREC");
			// PUBREL 只能带包号，剩余长度必须是 2（不能把 PUBREC 的原因码复制过去）
			Assertions.assertEquals(0x02, pubRel[1] & 0xFF,
				"PUBREL must only carry the packet id, remaining length should be 2");
			Assertions.assertEquals(packetId, packetIdOf(pubRel), "PUBREL must reuse the original packet id");
		} finally {
			stop(client);
			broker.close();
		}
	}

	/**
	 * 客户端必须服从 CONNACK 声明的上行接收上限，窗口满时不得继续发送。
	 */
	@Test
	void shouldRespectReceiveMaximumFromConnAck() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.mqtt5(1));
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_5, true);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive CONNECT");

			client.publish("/q13", "first".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1);
			byte[] first = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(first, "client should send the first QoS1 PUBLISH");
			int firstPacketId = publishPacketId(first);

			client.publish("/q13", "second".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1);
			Assertions.assertNull(broker.pollPacket(TYPE_PUBLISH, 800),
				"client must not exceed the receive maximum declared by the broker");

			// 第一条确认后额度释放，第二条才允许发出
			broker.write(pubReply(TYPE_PUBACK, firstPacketId, (byte) 0x00));
			byte[] second = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(second, "client should send the queued PUBLISH after the quota is released");
		} finally {
			stop(client);
			broker.close();
		}
	}

	/**
	 * 服务端保留会话时，客户端按原包号续传未完成的发布（带 DUP）。
	 */
	@Test
	void shouldResumePendingPublishWhenSessionPresent() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.default3());
		broker.setConnAckSpec(1, ConnAckSpec.sessionPresent3());
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_3_1_1, true, false);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive CONNECT");

			client.publish("/q14", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1);
			byte[] publish = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(publish, "client should send QoS1 PUBLISH");
			int packetId = publishPacketId(publish);

			// 断开连接，客户端自动重连
			broker.resetConnections();
			Assertions.assertTrue(broker.awaitConnect(2, 8_000), "client should reconnect");

			byte[] resumed = broker.awaitPacket(TYPE_PUBLISH, 5_000);
			Assertions.assertNotNull(resumed, "client should resume the pending publish after session restore");
			Assertions.assertEquals(packetId, publishPacketId(resumed), "resumed publish must keep the original packet id");
			Assertions.assertTrue((resumed[0] & 0x08) != 0, "resumed publish must set the DUP flag");
		} finally {
			stop(client);
			broker.close();
		}
	}

	/**
	 * 服务端未保留会话时，客户端不得重放旧的未完成发布。
	 */
	@Test
	void shouldNotResumePendingPublishWhenSessionNotPresent() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.default3());
		broker.setConnAckSpec(1, ConnAckSpec.default3());
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_3_1_1, true, false);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive CONNECT");

			client.publish("/q14", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1);
			byte[] publish = broker.awaitPacket(TYPE_PUBLISH, 3_000);
			Assertions.assertNotNull(publish, "client should send QoS1 PUBLISH");

			broker.resetConnections();
			Assertions.assertTrue(broker.awaitConnect(2, 8_000), "client should reconnect");

			Assertions.assertNull(broker.pollPacket(TYPE_PUBLISH, 1_500),
				"client must not replay the pending publish when the broker does not restore the session");
		} finally {
			stop(client);
			broker.close();
		}
	}

	/**
	 * 主动断开后调用无参 reconnect，必须重新拨号，对端只多收到一个 CONNECT。
	 */
	@Test
	void shouldReconnectAfterActiveDisconnect() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.default3());
		broker.setConnAckSpec(1, ConnAckSpec.default3());
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_3_1_1, false);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive the first CONNECT");

			client.disconnect();
			// 等待旧连接彻底结束
			Thread.sleep(500);
			Assertions.assertEquals(1, broker.getConnectCount(), "no reconnect should happen before reconnect() is called");

			client.reconnect();
			Assertions.assertTrue(broker.awaitConnect(2, 5_000), "reconnect() should dial the broker again");
			// 再等一会，确认没有额外的并发拨号
			Thread.sleep(800);
			Assertions.assertEquals(2, broker.getConnectCount(), "reconnect() must produce exactly one new CONNECT");
		} finally {
			stop(client);
			broker.close();
		}
	}

	/**
	 * 订阅确认到达前取消订阅：不能抛异常，对端要收到取消包，迟到的 SUBACK 不能复活监听。
	 */
	@Test
	void shouldAllowUnsubscribeBeforeSubAck() throws Exception {
		FakeBroker broker = new FakeBroker();
		broker.setConnAckSpec(0, ConnAckSpec.default3());
		MqttClient client = null;
		try {
			client = newClient(broker.getPort(), MqttVersion.MQTT_3_1_1, false);
			Assertions.assertTrue(broker.awaitConnect(1, 3_000), "broker should receive CONNECT");

			AtomicInteger received = new AtomicInteger();
			client.subQos1("/q23", (context, topicName, message, payload) -> received.incrementAndGet());
			byte[] subscribe = broker.awaitPacket(TYPE_SUBSCRIBE, 3_000);
			Assertions.assertNotNull(subscribe, "client should send SUBSCRIBE");

			// 确认到达前取消订阅，不能抛 UnsupportedOperationException
			final MqttClient target = client;
			Assertions.assertDoesNotThrow(() -> {
				target.unSubscribe("/q23");
			}, "unsubscribe before SubAck must not throw");
			Assertions.assertNotNull(broker.awaitPacket(TYPE_UNSUBSCRIBE, 3_000), "client should send UNSUBSCRIBE");

			// 迟到的 SUBACK 不能复活监听
			int subscribePacketId = packetIdOf(subscribe);
			broker.write(subAck(subscribePacketId, 0));
			Thread.sleep(300);
			broker.write(publish("/q23", "late".getBytes(StandardCharsets.UTF_8)));
			Thread.sleep(800);
			Assertions.assertEquals(0, received.get(), "a late SubAck must not revive the cancelled subscription");
		} finally {
			stop(client);
			broker.close();
		}
	}

	// ------------------------------------------------------------------ 辅助

	private static MqttClient newClient(int port, MqttVersion version, boolean pendingPublishQueueEnabled) {
		return newClient(port, version, pendingPublishQueueEnabled, true);
	}

	private static MqttClient newClient(int port, MqttVersion version, boolean pendingPublishQueueEnabled,
									   boolean cleanStart) {
		return MqttClient.create()
			.name("Mqtt-Protocol-Test")
			.ip("127.0.0.1")
			.port(port)
			.version(version)
			.cleanStart(cleanStart)
			.timeout(1)
			.connAckTimeout(2)
			.reInterval(200)
			.keepAliveSecs(120)
			.clientId("protocol-test-" + System.nanoTime())
			.pendingPublishQueueEnabled(pendingPublishQueueEnabled)
			.connectSync();
	}

	private static void stop(MqttClient client) {
		if (client != null) {
			client.stop();
		}
	}

	/**
	 * 构造 PUBACK / PUBREC / PUBREL / PUBCOMP 报文。
	 */
	private static byte[] pubReply(int type, int packetId, byte reasonCode) {
		return new byte[]{
			(byte) type, 0x03,
			(byte) ((packetId >> 8) & 0xFF), (byte) (packetId & 0xFF),
			reasonCode
		};
	}

	/**
	 * 构造 SUBACK 报文。
	 */
	private static byte[] subAck(int packetId, int reasonCode) {
		return new byte[]{
			(byte) TYPE_SUBACK, 0x03,
			(byte) ((packetId >> 8) & 0xFF), (byte) (packetId & 0xFF),
			(byte) reasonCode
		};
	}

	/**
	 * 构造 QoS 0 的 PUBLISH 报文。
	 */
	private static byte[] publish(String topic, byte[] payload) {
		byte[] topicBytes = topic.getBytes(StandardCharsets.UTF_8);
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		body.write((topicBytes.length >> 8) & 0xFF);
		body.write(topicBytes.length & 0xFF);
		body.write(topicBytes, 0, topicBytes.length);
		body.write(payload, 0, payload.length);
		byte[] bodyBytes = body.toByteArray();
		byte[] packet = new byte[bodyBytes.length + 2];
		packet[0] = (byte) TYPE_PUBLISH;
		packet[1] = (byte) bodyBytes.length;
		System.arraycopy(bodyBytes, 0, packet, 2, bodyBytes.length);
		return packet;
	}

	/**
	 * 提取 PUBLISH 报文的包号。
	 */
	private static int publishPacketId(byte[] packet) {
		int topicLength = ((packet[2] & 0xFF) << 8) | (packet[3] & 0xFF);
		int offset = 4 + topicLength;
		return ((packet[offset] & 0xFF) << 8) | (packet[offset + 1] & 0xFF);
	}

	/**
	 * 提取报文的包号（SUBSCRIBE / SUBACK 等）。
	 */
	private static int packetIdOf(byte[] packet) {
		return ((packet[2] & 0xFF) << 8) | (packet[3] & 0xFF);
	}

	/**
	 * CONNACK 描述。
	 */
	private static final class ConnAckSpec {
		private final boolean mqtt5;
		private final boolean sessionPresent;
		private final Integer receiveMaximum;

		private ConnAckSpec(boolean mqtt5, boolean sessionPresent, Integer receiveMaximum) {
			this.mqtt5 = mqtt5;
			this.sessionPresent = sessionPresent;
			this.receiveMaximum = receiveMaximum;
		}

		static ConnAckSpec default3() {
			return new ConnAckSpec(false, false, null);
		}

		static ConnAckSpec sessionPresent3() {
			return new ConnAckSpec(false, true, null);
		}

		static ConnAckSpec mqtt5(Integer receiveMaximum) {
			return new ConnAckSpec(true, false, receiveMaximum);
		}
	}

	/**
	 * 极简 fake broker：回 CONNACK，记录收到的报文，可按需回 PUBACK / PUBREC / SUBACK。
	 */
	private static final class FakeBroker implements AutoCloseable {
		private final ServerSocket serverSocket;
		private final Thread acceptThread;
		private final BlockingQueue<byte[]> packetQueue = new LinkedBlockingQueue<>();
		private final List<byte[]> receivedPackets = new CopyOnWriteArrayList<>();
		private final List<Socket> sockets = new CopyOnWriteArrayList<>();
		private final List<ConnAckSpec> connAckSpecs = new CopyOnWriteArrayList<>();
		private final AtomicInteger connectCount = new AtomicInteger();
		private volatile Socket currentSocket;
		private volatile boolean running = true;

		FakeBroker() throws IOException {
			serverSocket = new ServerSocket();
			serverSocket.setReuseAddress(true);
			serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
			acceptThread = new Thread(this::acceptLoop, "fake-protocol-broker-accept");
			acceptThread.setDaemon(true);
			acceptThread.start();
		}

		int getPort() {
			return serverSocket.getLocalPort();
		}

		int getConnectCount() {
			return connectCount.get();
		}

		void setConnAckSpec(int index, ConnAckSpec spec) {
			while (connAckSpecs.size() <= index) {
				connAckSpecs.add(ConnAckSpec.default3());
			}
			connAckSpecs.set(index, spec);
		}

		boolean awaitConnect(int expected, long timeoutMs) throws InterruptedException {
			long deadline = System.currentTimeMillis() + timeoutMs;
			while (System.currentTimeMillis() < deadline) {
				if (connectCount.get() >= expected) {
					return true;
				}
				Thread.sleep(20);
			}
			return connectCount.get() >= expected;
		}

		byte[] awaitPacket(int type, long timeoutMs) throws InterruptedException {
			long deadline = System.currentTimeMillis() + timeoutMs;
			while (System.currentTimeMillis() < deadline) {
				byte[] packet = packetQueue.poll(50, TimeUnit.MILLISECONDS);
				if (packet == null) {
					continue;
				}
				if ((packet[0] & 0xF0) == type) {
					return packet;
				}
			}
			return null;
		}

		byte[] pollPacket(int type, long timeoutMs) throws InterruptedException {
			return awaitPacket(type, timeoutMs);
		}

		void write(byte[] packet) throws IOException {
			Socket socket = currentSocket;
			if (socket == null) {
				throw new IOException("no active connection");
			}
			OutputStream out = socket.getOutputStream();
			synchronized (out) {
				out.write(packet);
				out.flush();
			}
		}

		/**
		 * 断开当前连接，模拟服务端重启。
		 */
		void resetConnections() {
			for (Socket socket : sockets) {
				try {
					socket.setSoLinger(true, 0);
				} catch (Exception ignore) {
					// ignore
				}
				try {
					socket.close();
				} catch (IOException ignore) {
					// ignore
				}
			}
			sockets.clear();
		}

		private void acceptLoop() {
			while (running) {
				try {
					Socket socket = serverSocket.accept();
					sockets.add(socket);
					currentSocket = socket;
					Thread worker = new Thread(() -> handle(socket), "fake-protocol-broker-worker");
					worker.setDaemon(true);
					worker.start();
				} catch (IOException e) {
					return;
				}
			}
		}

		private void handle(Socket socket) {
			try {
				InputStream in = socket.getInputStream();
				byte[] connect = readPacket(in);
				if (connect == null) {
					return;
				}
				receivedPackets.add(connect);
				int index = connectCount.getAndIncrement();
				ConnAckSpec spec = index < connAckSpecs.size()
					? connAckSpecs.get(index) : ConnAckSpec.default3();
				writeConnAck(socket.getOutputStream(), spec);
				while (running) {
					byte[] packet = readPacket(in);
					if (packet == null) {
						return;
					}
					receivedPackets.add(packet);
					packetQueue.offer(packet);
				}
			} catch (IOException ignore) {
				// 连接结束
			}
		}

		private static void writeConnAck(OutputStream out, ConnAckSpec spec) throws IOException {
			if (!spec.mqtt5) {
				out.write(new byte[]{
					(byte) TYPE_CONNACK, 0x03,
					(byte) (spec.sessionPresent ? 0x01 : 0x00), 0x00, 0x00
				});
			} else {
				ByteArrayOutputStream properties = new ByteArrayOutputStream();
				if (spec.receiveMaximum != null) {
					properties.write(0x21);
					properties.write((spec.receiveMaximum >> 8) & 0xFF);
					properties.write(spec.receiveMaximum & 0xFF);
				}
				byte[] propertyBytes = properties.toByteArray();
				out.write(new byte[]{
					(byte) TYPE_CONNACK, (byte) (3 + propertyBytes.length),
					(byte) (spec.sessionPresent ? 0x01 : 0x00), 0x00,
					(byte) propertyBytes.length
				});
				out.write(propertyBytes);
			}
			out.flush();
		}

		private static byte[] readPacket(InputStream in) throws IOException {
			int first = in.read();
			if (first == -1) {
				return null;
			}
			ByteArrayOutputStream head = new ByteArrayOutputStream();
			head.write(first);
			int multiplier = 1;
			int remainingLength = 0;
			int encoded;
			do {
				encoded = in.read();
				if (encoded == -1) {
					return null;
				}
				head.write(encoded);
				remainingLength += (encoded & 127) * multiplier;
				multiplier *= 128;
			} while ((encoded & 128) != 0);
			byte[] body = new byte[remainingLength];
			int offset = 0;
			while (offset < remainingLength) {
				int read = in.read(body, offset, remainingLength - offset);
				if (read == -1) {
					return null;
				}
				offset += read;
			}
			head.write(body);
			return head.toByteArray();
		}

		@Override
		public void close() throws IOException {
			running = false;
			resetConnections();
			try {
				serverSocket.close();
			} catch (IOException ignore) {
				// ignore
			}
			acceptThread.interrupt();
		}
	}

}
