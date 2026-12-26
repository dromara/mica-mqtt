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

import net.dreamlu.mica.net.client.ClientChannelContext;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 客户端断线重连后补发未确认 QoS1/2 消息的集成测试。
 * <p>
 * 用裸 socket 搭一个极简 broker：回 CONNACK（Session Present=1，客户端据此续传在途消息）、按需回 PUBREC，
 * 但**从不回 PUBACK / PUBCOMP**，用来制造"已发出但未确认"的消息。
 * <ul>
 *     <li>QoS1：未收到 PUBACK 的消息，重连后应重发 PUBLISH 并置 DUP=1，packetId 不变；</li>
 *     <li>QoS2：已收到 PUBREC 进入 PUBREL 阶段的消息，重连后应重发 PUBREL，而不是重发 PUBLISH。</li>
 * </ul>
 */
class MqttClientPendingPublishResendTest {
	/**
	 * QoS1 报文类型（PUBLISH）。
	 */
	private static final int TYPE_PUBLISH = 3;
	/**
	 * PUBREL 报文类型。
	 */
	private static final int TYPE_PUBREL = 6;

	/**
	 * 断线重连后，未收到 PUBACK 的 QoS1 消息必须补发，且置 DUP=1、packetId 不变。
	 */
	@Test
	@Timeout(60)
	void reconnect_resendsUnackedQos1Publish() throws Exception {
		try (RecordingBroker broker = RecordingBroker.create(false)) {
			MqttClientCreator creator = newClient(broker.getPort());
			MqttClient client = creator.connectSync();
			try {
				awaitAccepted(client);
				client.publish("resend/qos1", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS1);
				Assertions.assertTrue(broker.awaitPacket(TYPE_PUBLISH, 1, 1, 10_000),
					"broker 应收到首次发布的 PUBLISH");

				List<Packet> firstRound = broker.packetsOf(TYPE_PUBLISH, 1);
				Packet published = firstRound.get(0);
				Assertions.assertEquals("resend/qos1", published.topic, "首次发布的 topic 应正确");
				Assertions.assertFalse(published.dup, "首次发布不应置 DUP");

				// broker 从不回 PUBACK，消息应仍留在客户端 session 里
				Assertions.assertEquals(1, creator.getClientSession().getPendingPublishes().size(),
					"未收到 PUBACK 时消息应保留在客户端 session 中");

				// 模拟断线：TCP RST，客户端自动重连
				broker.resetConnections();
				Assertions.assertTrue(broker.awaitPacket(TYPE_PUBLISH, 1, 2, 20_000),
					"重连后应补发未确认的 QoS1 消息");

				Packet resent = broker.packetsOf(TYPE_PUBLISH, 2).get(0);
				Assertions.assertTrue(resent.dup, "补发的 PUBLISH 必须置 DUP=1");
				Assertions.assertEquals(published.packetId, resent.packetId, "补发的 packetId 必须保持不变");
				Assertions.assertEquals(published.topic, resent.topic, "补发的 topic 必须保持不变");
			} finally {
				client.stop();
			}
		}
	}

	/**
	 * QoS2 已进入 PUBREL 阶段（收到过 PUBREC）时，重连后应补发 PUBREL 而不是 PUBLISH。
	 */
	@Test
	@Timeout(60)
	void reconnect_resendsPubRelWhenQos2InPubRelPhase() throws Exception {
		try (RecordingBroker broker = RecordingBroker.create(true)) {
			MqttClientCreator creator = newClient(broker.getPort());
			MqttClient client = creator.connectSync();
			try {
				awaitAccepted(client);
				client.publish("resend/qos2", "payload".getBytes(StandardCharsets.UTF_8), MqttQoS.QOS2);
				Assertions.assertTrue(broker.awaitPacket(TYPE_PUBLISH, 1, 1, 10_000), "broker 应收到首次发布的 PUBLISH");
				// broker 回了 PUBREC，客户端进入 PUBREL 阶段并发出 PUBREL
				Assertions.assertTrue(broker.awaitPacket(TYPE_PUBREL, 1, 1, 10_000), "broker 应收到 PUBREL");
				Packet pubRel = broker.packetsOf(TYPE_PUBREL, 1).get(0);

				broker.resetConnections();
				Assertions.assertTrue(broker.awaitPacket(TYPE_PUBREL, 1, 2, 20_000),
					"重连后应补发 PUBREL");
				Packet resent = broker.packetsOf(TYPE_PUBREL, 2).get(0);
				Assertions.assertEquals(pubRel.packetId, resent.packetId, "补发的 PUBREL packetId 必须保持不变");
				Assertions.assertTrue(broker.packetsOf(TYPE_PUBLISH, 2).isEmpty(),
					"已进入 PUBREL 阶段的消息不应再补发 PUBLISH");
			} finally {
				client.stop();
			}
		}
	}

	/**
	 * 重传次数与间隔可配置。
	 */
	@Test
	void publishRetryPolicy_usesConfiguredValues() {
		MqttClientCreator creator = MqttClient.create()
			.ip("127.0.0.1")
			.port(1883)
			.clientId("retry-policy-test")
			.publishRetryCount(7)
			.publishRetryIntervalSecs(3);
		Assertions.assertEquals(7, creator.getPublishRetryCount(), "重传次数应取配置值");
		Assertions.assertEquals(3, creator.getPublishRetryIntervalSecs(), "重传间隔应取配置值");
	}

	private static MqttClientCreator newClient(int port) {
		return MqttClient.create()
			.ip("127.0.0.1")
			.port(port)
			.clientId("resend-client-" + System.nanoTime())
			.cleanStart(false)
			.reconnect(true)
			.reInterval(200)
			.connAckTimeout(10);
	}

	/**
	 * 等待客户端连接就绪，避免 publish 落到"未连接"分支。
	 *
	 * @param client 客户端
	 * @throws InterruptedException 等待被中断
	 */
	private static void awaitAccepted(MqttClient client) throws InterruptedException {
		boolean ready = waitUntil(() -> {
			ClientChannelContext context = client.getContext();
			return context != null && context.isAccepted();
		}, 10_000);
		Assertions.assertTrue(ready, "客户端应在超时前连接就绪");
	}

	/**
	 * 收到的一个 MQTT 报文。
	 *
	 * @param type    报文类型
	 * @param dup     DUP 标志
	 * @param qos     QoS 等级
	 * @param packetId 包 id，QoS0 为 -1
	 * @param topic   主题，PUBREL 为 null
	 */
	private static final class Packet {
		private final int type;
		private final boolean dup;
		private final int qos;
		private final int packetId;
		private final String topic;
		private final int connectionId;

		private Packet(int type, boolean dup, int qos, int packetId, String topic, int connectionId) {
			this.type = type;
			this.dup = dup;
			this.qos = qos;
			this.packetId = packetId;
			this.topic = topic;
			this.connectionId = connectionId;
		}
	}

	/**
	 * 极简 MQTT broker：回 CONNACK，按需回 PUBREC，记录 PUBLISH / PUBREL，从不回 PUBACK / PUBCOMP。
	 */
	private static final class RecordingBroker implements AutoCloseable {
		private final ServerSocket serverSocket;
		private final boolean autoPubRec;
		private final List<Packet> packets = new CopyOnWriteArrayList<>();
		private final List<Socket> activeSockets = new CopyOnWriteArrayList<>();
		private final AtomicInteger connectionCounter = new AtomicInteger();
		private volatile boolean running = true;

		private RecordingBroker(ServerSocket serverSocket, boolean autoPubRec) {
			this.serverSocket = serverSocket;
			this.autoPubRec = autoPubRec;
		}

		static RecordingBroker create(boolean autoPubRec) throws IOException {
			ServerSocket serverSocket = new ServerSocket();
			serverSocket.setReuseAddress(true);
			serverSocket.bind(new InetSocketAddress("127.0.0.1", 0));
			RecordingBroker broker = new RecordingBroker(serverSocket, autoPubRec);
			broker.start();
			return broker;
		}

		int getPort() {
			return serverSocket.getLocalPort();
		}

		List<Packet> packetsOf(int type, int connectionId) {
			List<Packet> result = new CopyOnWriteArrayList<>();
			for (Packet packet : packets) {
				if (packet.type == type && packet.connectionId == connectionId) {
					result.add(packet);
				}
			}
			return result;
		}

		/**
		 * 等待指定连接上收到指定类型的报文。
		 *
		 * @param type         报文类型
		 * @param expected     期望条数
		 * @param connectionId 连接序号
		 * @param timeoutMs    超时（毫秒）
		 * @return 是否在超时前满足条件
		 */
		boolean awaitPacket(int type, int expected, int connectionId, long timeoutMs) throws InterruptedException {
			return waitUntil(() -> packetsOf(type, connectionId).size() >= expected, timeoutMs);
		}

		/**
		 * 断开当前所有连接（TCP RST），让客户端立刻感知到断线并触发重连。
		 */
		void resetConnections() {
			for (Socket socket : activeSockets) {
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
			activeSockets.clear();
		}

		private void start() {
			Thread thread = new Thread(() -> {
				while (running) {
					try {
						Socket socket = serverSocket.accept();
						activeSockets.add(socket);
						int connectionId = connectionCounter.incrementAndGet();
						Thread worker = new Thread(() -> handleSocket(socket, connectionId), "recording-mqtt-broker-worker");
						worker.setDaemon(true);
						worker.start();
					} catch (IOException e) {
						if (running) {
							// 忽略 accept 失败，退出循环即可
						}
						return;
					}
				}
			}, "recording-mqtt-broker-accept");
			thread.setDaemon(true);
			thread.start();
		}

		private void handleSocket(Socket socket, int connectionId) {
			try {
				InputStream inputStream = socket.getInputStream();
				OutputStream outputStream = socket.getOutputStream();
				// 第一个报文是 CONNECT
				if (readPacket(inputStream) == null) {
					return;
				}
				writeConnAck(outputStream, connectionId);
				while (running) {
					Packet packet = readPacket(inputStream);
					if (packet == null) {
						return;
					}
					if (packet.type != TYPE_PUBLISH && packet.type != TYPE_PUBREL) {
						continue;
					}
					packets.add(new Packet(packet.type, packet.dup, packet.qos, packet.packetId,
						packet.topic, connectionId));
					if (autoPubRec && packet.type == TYPE_PUBLISH && packet.qos == 2) {
						writePubRec(outputStream, packet.packetId);
					}
				}
			} catch (IOException ignore) {
				// 连接断开属正常路径
			}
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
		}

		private static void writeConnAck(OutputStream outputStream, int connectionId) throws IOException {
			// 首连 Session Present=0（cleanStart=false 时服务端新建会话）；重连 Session Present=1：
			// 客户端据此在重连后续传未确认的在途消息（Session Present=0 会结束旧交换）
			byte sessionPresent = connectionId > 1 ? (byte) 0x01 : (byte) 0x00;
			outputStream.write(new byte[]{0x20, 0x03, sessionPresent, 0x00, 0x00});
			outputStream.flush();
		}

		private static void writePubRec(OutputStream outputStream, int packetId) throws IOException {
			outputStream.write(new byte[]{0x50, 0x02, (byte) ((packetId >> 8) & 0xFF), (byte) (packetId & 0xFF)});
			outputStream.flush();
		}

		/**
		 * 读取一个 MQTT 报文并解析出类型、DUP、QoS、packetId 与主题。
		 *
		 * @param inputStream 输入流
		 * @return 报文，连接结束时返回 null
		 */
		private static Packet readPacket(InputStream inputStream) throws IOException {
			int firstByte = inputStream.read();
			if (firstByte == -1) {
				return null;
			}
			int multiplier = 1;
			int remainingLength = 0;
			int encodedByte;
			do {
				encodedByte = inputStream.read();
				if (encodedByte == -1) {
					throw new EOFException("Incomplete MQTT remaining length.");
				}
				remainingLength += (encodedByte & 127) * multiplier;
				multiplier *= 128;
			} while ((encodedByte & 128) != 0);
			byte[] body = new byte[remainingLength];
			int offset = 0;
			while (offset < remainingLength) {
				int read = inputStream.read(body, offset, remainingLength - offset);
				if (read == -1) {
					throw new EOFException("Incomplete MQTT packet body.");
				}
				offset += read;
			}
			int type = (firstByte >> 4) & 0x0F;
			boolean dup = (firstByte & 0x08) != 0;
			int qos = (firstByte & 0x06) >> 1;
			String topic = null;
			int packetId = -1;
			if (type == TYPE_PUBLISH) {
				int topicLength = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
				topic = new String(body, 2, topicLength, StandardCharsets.UTF_8);
				if (qos > 0) {
					int idOffset = 2 + topicLength;
					packetId = ((body[idOffset] & 0xFF) << 8) | (body[idOffset + 1] & 0xFF);
				}
			} else if (type == TYPE_PUBREL) {
				packetId = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
			}
			return new Packet(type, dup, qos, packetId, topic, 0);
		}
	}

	private static boolean waitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return true;
			}
			TimeUnit.MILLISECONDS.sleep(20);
		}
		return condition.getAsBoolean();
	}
}
