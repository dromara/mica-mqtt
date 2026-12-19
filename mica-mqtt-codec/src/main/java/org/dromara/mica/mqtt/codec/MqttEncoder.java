/*
 * Copyright 2014 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.dromara.mica.mqtt.codec;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.utils.buffer.ByteBufferUtil;
import net.dreamlu.mica.net.utils.hutool.FastByteBuffer;
import org.dromara.mica.mqtt.codec.codes.MqttSubAckReasonCode;
import org.dromara.mica.mqtt.codec.exception.EncoderException;
import org.dromara.mica.mqtt.codec.exception.MqttIdentifierRejectedException;
import org.dromara.mica.mqtt.codec.message.*;
import org.dromara.mica.mqtt.codec.message.builder.MqttSubscriptionOption;
import org.dromara.mica.mqtt.codec.message.builder.MqttTopicSubscription;
import org.dromara.mica.mqtt.codec.message.header.*;
import org.dromara.mica.mqtt.codec.message.payload.MqttConnectPayload;
import org.dromara.mica.mqtt.codec.message.payload.MqttSubscribePayload;
import org.dromara.mica.mqtt.codec.message.payload.MqttUnsubAckPayload;
import org.dromara.mica.mqtt.codec.message.payload.MqttUnsubscribePayload;
import org.dromara.mica.mqtt.codec.properties.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;

/**
 * Encodes Mqtt messages into bytes following the protocol specification v3.1
 * as described here <a href="https://public.dhe.ibm.com/software/dw/webservices/ws-mqtt/mqtt-v3r1.html">MQTTV3.1</a>
 * or v5.0 as described here <a href="https://docs.oasis-open.org/mqtt/mqtt/v5.0/mqtt-v5.0.html">MQTTv5.0</a> -
 * depending on the version specified in the first CONNECT message that goes through the channel.
 *
 * @author netty
 * @author L.cm
 */
public final class MqttEncoder {
	public static final MqttEncoder INSTANCE = new MqttEncoder();

	private MqttEncoder() {
	}

	private static ByteBuffer encodeConnectMessage(ChannelContext ctx, MqttConnectMessage message) {
		int payloadBufferSize = 0;

		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		MqttConnectVariableHeader variableHeader = message.variableHeader();
		MqttConnectPayload payload = message.payload();
		MqttVersion mqttVersion = MqttVersion.fromProtocolNameAndLevel(variableHeader.name(), (byte) variableHeader.version());
		MqttCodecUtil.setMqttVersion(ctx, mqttVersion);

		// as MQTT 3.1 & 3.1.1 spec, If the User Name Flag is set to 0, the Password Flag MUST be set to 0
		if (!variableHeader.hasUsername() && variableHeader.hasPassword()) {
			throw new EncoderException("Without a username, the password MUST be not set");
		}

		// Client id
		String clientIdentifier = payload.clientIdentifier();
		if (MqttCodecUtil.isInvalidClientId(mqttVersion, MqttConstant.DEFAULT_MAX_CLIENT_ID_LENGTH, clientIdentifier)) {
			throw new MqttIdentifierRejectedException("invalid clientIdentifier: " + clientIdentifier);
		}
		byte[] clientIdentifierBytes = encodeStringUtf8(clientIdentifier);
		payloadBufferSize += 2 + clientIdentifierBytes.length;

		// Will topic and message
		byte[] willTopicBytes = ByteBufferUtil.EMPTY_BYTES;
		byte[] willMessageBytes = ByteBufferUtil.EMPTY_BYTES;
		if (variableHeader.isWillFlag()) {
			String willTopic = payload.willTopic();
			willTopicBytes = willTopic != null ? encodeStringUtf8(willTopic) : ByteBufferUtil.EMPTY_BYTES;
			byte[] willMessage = payload.willMessageInBytes();
			willMessageBytes = willMessage != null ? willMessage : ByteBufferUtil.EMPTY_BYTES;
			payloadBufferSize += 2 + willTopicBytes.length;
			payloadBufferSize += 2 + willMessageBytes.length;
		}

		byte[] userNameBytes = ByteBufferUtil.EMPTY_BYTES;
		if (variableHeader.hasUsername()) {
			String userName = payload.username();
			userNameBytes = userName != null ? encodeStringUtf8(userName) : ByteBufferUtil.EMPTY_BYTES;
			payloadBufferSize += 2 + userNameBytes.length;
		}

		byte[] passwordBytes = ByteBufferUtil.EMPTY_BYTES;
		if (variableHeader.hasPassword()) {
			byte[] password = payload.passwordInBytes();
			passwordBytes = password != null ? password : ByteBufferUtil.EMPTY_BYTES;
			payloadBufferSize += 2 + passwordBytes.length;
		}

		// Fixed and variable header
		byte[] protocolNameBytes = mqttVersion.protocolNameBytes();
		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion, message.variableHeader().properties());

		final byte[] willPropertiesBytes;
		if (variableHeader.isWillFlag()) {
			willPropertiesBytes = encodePropertiesIfNeeded(mqttVersion, payload.willProperties());
			payloadBufferSize += willPropertiesBytes.length;
		} else {
			willPropertiesBytes = ByteBufferUtil.EMPTY_BYTES;
		}
		int variableHeaderBufferSize = 2 + protocolNameBytes.length + 4 + propertiesBytes.length;

		int variablePartSize = variableHeaderBufferSize + payloadBufferSize;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);
		// 申请 ByteBuffer
		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(mqttFixedHeader));
		writeVariableLengthInt(buf, variablePartSize);
		buf.putShort((short) protocolNameBytes.length);
		buf.put(protocolNameBytes);

		buf.put((byte) variableHeader.version());
		buf.put((byte) getConnVariableHeaderFlag(variableHeader));
		buf.putShort((short) variableHeader.keepAliveTimeSeconds());
		buf.put(propertiesBytes);

		// Payload
		buf.putShort((short) clientIdentifierBytes.length);
		buf.put(clientIdentifierBytes, 0, clientIdentifierBytes.length);
		if (variableHeader.isWillFlag()) {
			buf.put(willPropertiesBytes, 0, willPropertiesBytes.length);
			buf.putShort((short) willTopicBytes.length);
			buf.put(willTopicBytes, 0, willTopicBytes.length);
			buf.putShort((short) willMessageBytes.length);
			buf.put(willMessageBytes, 0, willMessageBytes.length);
		}
		if (variableHeader.hasUsername()) {
			buf.putShort((short) userNameBytes.length);
			buf.put(userNameBytes, 0, userNameBytes.length);
		}
		if (variableHeader.hasPassword()) {
			buf.putShort((short) passwordBytes.length);
			buf.put(passwordBytes, 0, passwordBytes.length);
		}
		return buf;
	}

	private static int getConnVariableHeaderFlag(MqttConnectVariableHeader variableHeader) {
		int flagByte = 0;
		if (variableHeader.hasUsername()) {
			flagByte |= 0x80;
		}
		if (variableHeader.hasPassword()) {
			flagByte |= 0x40;
		}
		if (variableHeader.isWillRetain()) {
			flagByte |= 0x20;
		}
		flagByte |= (variableHeader.willQos() & 0x03) << 3;
		if (variableHeader.isWillFlag()) {
			flagByte |= 0x04;
		}
		if (variableHeader.isCleanStart()) {
			flagByte |= 0x02;
		}
		return flagByte;
	}

	private static ByteBuffer encodeConnAckMessage(ChannelContext ctx, MqttConnAckMessage message) {
		final MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion, message.variableHeader().properties());
		int variablePartSize = 2 + propertiesBytes.length;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);
		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(message.fixedHeader()));
		writeVariableLengthInt(buf, variablePartSize);
		buf.put((byte) (message.variableHeader().isSessionPresent() ? 0x01 : 0x00));
		buf.put(message.variableHeader().connectReturnCode().value());
		buf.put(propertiesBytes);
		return buf;
	}

	private static ByteBuffer encodeSubscribeMessage(ChannelContext ctx, MqttSubscribeMessage message) {
		MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion,
			message.variableHeader().properties());

		final int variableHeaderBufferSize = 2 + propertiesBytes.length;
		int payloadBufferSize = 0;

		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		MqttMessageIdVariableHeader variableHeader = message.variableHeader();
		MqttSubscribePayload payload = message.payload();

		// 预编码所有 topic，避免重复编码，使用数组存储
		List<MqttTopicSubscription> topicSubscriptions = payload.topicSubscriptions();
		int topicCount = topicSubscriptions.size();
		byte[][] topicBytesArray = new byte[topicCount][];
		for (int i = 0; i < topicCount; i++) {
			MqttTopicSubscription topic = topicSubscriptions.get(i);
			byte[] topicFilterBytes = encodeStringUtf8(topic.topicFilter());
			topicBytesArray[i] = topicFilterBytes;
			payloadBufferSize += 2 + topicFilterBytes.length + 1;
		}

		int variablePartSize = variableHeaderBufferSize + payloadBufferSize;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);

		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(mqttFixedHeader));
		writeVariableLengthInt(buf, variablePartSize);

		// Variable Header
		int messageId = variableHeader.messageId();
		buf.putShort((short) messageId);
		buf.put(propertiesBytes);

		// Payload
		for (int i = 0; i < topicCount; i++) {
			MqttTopicSubscription topic = topicSubscriptions.get(i);
			byte[] topicNameBytes = topicBytesArray[i];
			buf.putShort((short) topicNameBytes.length);
			buf.put(topicNameBytes, 0, topicNameBytes.length);
			if (mqttVersion == MqttVersion.MQTT_3_1_1 || mqttVersion == MqttVersion.MQTT_3_1) {
				buf.put((byte) topic.qualityOfService().value());
			} else {
				// option
				final MqttSubscriptionOption option = topic.option();
				int optionEncoded = option.retainHandling().value() << 4;
				if (option.isRetainAsPublished()) {
					optionEncoded |= 0x08;
				}
				if (option.isNoLocal()) {
					optionEncoded |= 0x04;
				}
				optionEncoded |= option.qos().value();
				buf.put((byte) optionEncoded);
			}
		}
		return buf;
	}

	private static ByteBuffer encodeUnSubscribeMessage(ChannelContext ctx, MqttUnSubscribeMessage message) {
		MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion,
			message.variableHeader().properties());

		final int variableHeaderBufferSize = 2 + propertiesBytes.length;
		int payloadBufferSize = 0;

		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		MqttMessageIdVariableHeader variableHeader = message.variableHeader();
		MqttUnsubscribePayload payload = message.payload();

		// 预编码所有 topic，避免重复编码，使用数组存储
		List<String> topics = payload.topics();
		int topicCount = topics.size();
		byte[][] topicBytesArray = new byte[topicCount][];
		for (int i = 0; i < topicCount; i++) {
			String topicName = topics.get(i);
			byte[] topicNameBytes = encodeStringUtf8(topicName);
			topicBytesArray[i] = topicNameBytes;
			payloadBufferSize += 2 + topicNameBytes.length;
		}

		int variablePartSize = variableHeaderBufferSize + payloadBufferSize;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);

		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(mqttFixedHeader));
		writeVariableLengthInt(buf, variablePartSize);

		// Variable Header
		int messageId = variableHeader.messageId();
		buf.putShort((short) messageId);
		buf.put(propertiesBytes);

		// Payload
		for (int i = 0; i < topicCount; i++) {
			byte[] topicNameBytes = topicBytesArray[i];
			buf.putShort((short) topicNameBytes.length);
			buf.put(topicNameBytes, 0, topicNameBytes.length);
		}
		return buf;
	}

	private static ByteBuffer encodeSubAckMessage(ChannelContext ctx, MqttSubAckMessage message) {
		MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
		return encodeSubAckMessage(mqttVersion, message);
	}

	static ByteBuffer encodeSubAckMessage(MqttVersion mqttVersion, MqttSubAckMessage message) {
		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion,
			message.variableHeader().properties());
		int variableHeaderBufferSize = 2 + propertiesBytes.length;
		int payloadBufferSize = message.payload().grantedQoSLevels().size();
		int variablePartSize = variableHeaderBufferSize + payloadBufferSize;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);
		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(message.fixedHeader()));
		writeVariableLengthInt(buf, variablePartSize);
		buf.putShort((short) message.variableHeader().messageId());
		buf.put(propertiesBytes);
		for (Short code : message.payload().reasonCodes()) {
			// MQTT 3.1.1 的 SUBACK 只允许 0x00/0x01/0x02/0x80 四个值，
			// MQTT 5.0 的细分失败码（0x87/0x8F/0x9E/0xA1/0xA2 等）在 3.x 下必须统一映射为 0x80。
			buf.put(limitSubAckReasonCode(code, mqttVersion));
		}
		return buf;
	}

	/**
	 * 按协议版本收敛 SUBACK 原因码。
	 *
	 * @param code        原始原因码字节值
	 * @param mqttVersion 协议版本
	 * @return 编码用的原因码字节值
	 */
	private static byte limitSubAckReasonCode(short code, MqttVersion mqttVersion) {
		MqttSubAckReasonCode reasonCode = MqttSubAckReasonCode.fromValue((byte) code);
		if (reasonCode == null) {
			return MqttSubAckReasonCode.UNSPECIFIED_ERROR.value();
		}
		return reasonCode.limitForMqttVersion(mqttVersion).value();
	}

	private static ByteBuffer encodeUnSubAckMessage(ChannelContext ctx, MqttUnSubAckMessage message) {
		MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
		return encodeUnSubAckMessage(mqttVersion, message);
	}

	static ByteBuffer encodeUnSubAckMessage(MqttVersion mqttVersion, MqttUnSubAckMessage message) {
		MqttMessageIdVariableHeader variableHeader = message.variableHeader();
		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion, variableHeader.properties());

		int variableHeaderBufferSize = 2 + propertiesBytes.length;
		MqttUnsubAckPayload payload = message.payload();
		// MQTT 3.x UNSUBACK 仅包含 Packet Identifier，reason code payload 是 MQTT 5.0 新增内容。
		boolean needIncludePayload = mqttVersion == MqttVersion.MQTT_5 && payload != null;
		int payloadBufferSize = needIncludePayload ? payload.unsubscribeReasonCodes().size() : 0;
		int variablePartSize = variableHeaderBufferSize + payloadBufferSize;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);
		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(message.fixedHeader()));
		writeVariableLengthInt(buf, variablePartSize);
		buf.putShort((short) variableHeader.messageId());
		buf.put(propertiesBytes);

		if (needIncludePayload) {
			for (Short reasonCode : payload.unsubscribeReasonCodes()) {
				buf.put(reasonCode.byteValue());
			}
		}
		return buf;
	}

	private static ByteBuffer encodePublishMessage(ChannelContext ctx, MqttPublishMessage message) {
		MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		MqttPublishVariableHeader variableHeader = message.variableHeader();
		byte[] payload = message.payload() == null ? ByteBufferUtil.EMPTY_BYTES : message.payload();

		String topicName = variableHeader.topicName();
		byte[] topicNameBytes = encodeStringUtf8(topicName);

		byte[] propertiesBytes = encodePropertiesIfNeeded(mqttVersion,
			message.variableHeader().properties());

		int variableHeaderBufferSize = 2 + topicNameBytes.length +
			(mqttFixedHeader.qosLevel().value() > 0 ? 2 : 0) + propertiesBytes.length;
		int payloadBufferSize = payload.length;
		int variablePartSize = variableHeaderBufferSize + payloadBufferSize;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variablePartSize);

		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variablePartSize);
		buf.put(getFixedHeaderByte1(mqttFixedHeader));
		writeVariableLengthInt(buf, variablePartSize);
		buf.putShort((short) topicNameBytes.length);
		buf.put(topicNameBytes);
		if (mqttFixedHeader.qosLevel().value() > 0) {
			buf.putShort((short) variableHeader.packetId());
		}
		buf.put(propertiesBytes);
		buf.put(payload);
		return buf;
	}

	private static ByteBuffer encodePubReplyMessage(ChannelContext ctx, MqttMessage message) {
		if (message.variableHeader() instanceof MqttPubReplyMessageVariableHeader) {
			MqttFixedHeader mqttFixedHeader = message.fixedHeader();
			MqttPubReplyMessageVariableHeader variableHeader =
				(MqttPubReplyMessageVariableHeader) message.variableHeader();
			final byte[] propertiesBytes;
			final boolean includeReasonCode;
			final int variableHeaderBufferSize;
			final MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
			if (mqttVersion == MqttVersion.MQTT_5 &&
				(variableHeader.reasonCode() != MqttPubReplyMessageVariableHeader.REASON_CODE_OK ||
					!variableHeader.properties().isEmpty())) {
				propertiesBytes = encodeProperties(variableHeader.properties());
				includeReasonCode = true;
				variableHeaderBufferSize = 3 + propertiesBytes.length;
			} else {
				propertiesBytes = ByteBufferUtil.EMPTY_BYTES;
				includeReasonCode = false;
				variableHeaderBufferSize = 2;
			}

			final int fixedHeaderBufferSize = 1 + getVariableLengthInt(variableHeaderBufferSize);
			ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variableHeaderBufferSize);
			buf.put(getFixedHeaderByte1(mqttFixedHeader));
			writeVariableLengthInt(buf, variableHeaderBufferSize);
			buf.putShort((short) variableHeader.messageId());
			if (includeReasonCode) {
				buf.put(variableHeader.reasonCode());
			}
			buf.put(propertiesBytes);
			return buf;
		} else {
			return encodeMessageWithOnlySingleByteFixedHeaderAndMessageId(message);
		}
	}

	private static ByteBuffer encodeMessageWithOnlySingleByteFixedHeaderAndMessageId(MqttMessage message) {
		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		MqttMessageIdVariableHeader variableHeader = (MqttMessageIdVariableHeader) message.variableHeader();
		// variable part only has a message id
		int variableHeaderBufferSize = 2;
		int fixedHeaderBufferSize = 1 + getVariableLengthInt(variableHeaderBufferSize);
		ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variableHeaderBufferSize);
		buf.put(getFixedHeaderByte1(mqttFixedHeader));
		writeVariableLengthInt(buf, variableHeaderBufferSize);
		buf.putShort((short) variableHeader.messageId());
		return buf;
	}

	private static ByteBuffer encodeReasonCodePlusPropertiesMessage(ChannelContext ctx, MqttMessage message) {
		if (message.variableHeader() instanceof MqttReasonCodeAndPropertiesVariableHeader) {
			MqttVersion mqttVersion = MqttCodecUtil.getMqttVersion(ctx);
			MqttFixedHeader mqttFixedHeader = message.fixedHeader();
			MqttReasonCodeAndPropertiesVariableHeader variableHeader =
				(MqttReasonCodeAndPropertiesVariableHeader) message.variableHeader();

			final byte[] propertiesBytes;
			final boolean includeReasonCode;
			final int variableHeaderBufferSize;
			if (mqttVersion == MqttVersion.MQTT_5 &&
				(variableHeader.reasonCode() != MqttReasonCodeAndPropertiesVariableHeader.REASON_CODE_OK ||
					!variableHeader.properties().isEmpty())) {
				propertiesBytes = encodeProperties(variableHeader.properties());
				includeReasonCode = true;
				variableHeaderBufferSize = 1 + propertiesBytes.length;
			} else {
				propertiesBytes = ByteBufferUtil.EMPTY_BYTES;
				includeReasonCode = false;
				variableHeaderBufferSize = 0;
			}
			final int fixedHeaderBufferSize = 1 + getVariableLengthInt(variableHeaderBufferSize);
			ByteBuffer buf = ByteBuffer.allocate(fixedHeaderBufferSize + variableHeaderBufferSize);
			buf.put(getFixedHeaderByte1(mqttFixedHeader));
			writeVariableLengthInt(buf, variableHeaderBufferSize);
			if (includeReasonCode) {
				buf.put(variableHeader.reasonCode());
			}
			buf.put(propertiesBytes);
			return buf;
		} else {
			return encodeMessageWithOnlySingleByteFixedHeader(message);
		}
	}

	private static ByteBuffer encodeMessageWithOnlySingleByteFixedHeader(MqttMessage message) {
		MqttFixedHeader mqttFixedHeader = message.fixedHeader();
		ByteBuffer buf = ByteBuffer.allocate(2);
		buf.put(getFixedHeaderByte1(mqttFixedHeader));
		buf.put((byte) 0);
		return buf;
	}

	private static byte[] encodePropertiesIfNeeded(MqttVersion mqttVersion,
												   MqttProperties mqttProperties) {
		if (mqttVersion == MqttVersion.MQTT_5) {
			return encodeProperties(mqttProperties);
		}
		return ByteBufferUtil.EMPTY_BYTES;
	}

	public static byte[] encodeProperties(MqttProperties mqttProperties) {
		Collection<? extends MqttProperty> properties = mqttProperties.listAll();
		// 根据属性数量动态计算缓冲区初始容量，避免过度分配或不足分配
		int propCount = properties.size();
		int initialCapacity = Math.min(1024, Math.max(64, propCount * 12));
		FastByteBuffer writeBuffer = new FastByteBuffer(initialCapacity);
		for (MqttProperty<?> property : properties) {
			int propertyId = property.propertyId();
			MqttPropertyType propertyType = MqttPropertyType.valueOf(propertyId);
			switch (propertyType) {
				case PAYLOAD_FORMAT_INDICATOR:
				case REQUEST_PROBLEM_INFORMATION:
				case REQUEST_RESPONSE_INFORMATION:
				case MAXIMUM_QOS:
				case RETAIN_AVAILABLE:
				case WILDCARD_SUBSCRIPTION_AVAILABLE:
				case SUBSCRIPTION_IDENTIFIER_AVAILABLE:
				case SHARED_SUBSCRIPTION_AVAILABLE:
					writeBuffer.writeVarLengthInt(propertyId);
					final byte bytePropValue = ((IntegerProperty) property).value().byteValue();
					writeBuffer.writeByte(bytePropValue);
					break;
				case SERVER_KEEP_ALIVE:
				case RECEIVE_MAXIMUM:
				case TOPIC_ALIAS_MAXIMUM:
				case TOPIC_ALIAS:
					writeBuffer.writeVarLengthInt(propertyId);
					final short twoBytesInPropValue =
						((IntegerProperty) property).value().shortValue();
					writeBuffer.writeShortBE(twoBytesInPropValue);
					break;
				case MESSAGE_EXPIRY_INTERVAL:
				case SESSION_EXPIRY_INTERVAL:
				case WILL_DELAY_INTERVAL:
				case MAXIMUM_PACKET_SIZE:
					writeBuffer.writeVarLengthInt(propertyId);
					final int fourBytesIntPropValue = ((IntegerProperty) property).value();
					writeBuffer.writeIntBE(fourBytesIntPropValue);
					break;
				case SUBSCRIPTION_IDENTIFIER:
					writeBuffer.writeVarLengthInt(propertyId);
					final int vbi = ((IntegerProperty) property).value();
					writeBuffer.writeVarLengthInt(vbi);
					break;
				case CONTENT_TYPE:
				case RESPONSE_TOPIC:
				case ASSIGNED_CLIENT_IDENTIFIER:
				case AUTHENTICATION_METHOD:
				case RESPONSE_INFORMATION:
				case SERVER_REFERENCE:
				case REASON_STRING:
					writeBuffer.writeVarLengthInt(propertyId);
					writeEagerUTF8String(writeBuffer, ((StringProperty) property).value());
					break;
				case USER_PROPERTY:
					final List<StringPair> pairs =
						((UserProperties) property).value();
					for (StringPair pair : pairs) {
						writeBuffer.writeVarLengthInt(propertyId);
						writeEagerUTF8String(writeBuffer, pair.key);
						writeEagerUTF8String(writeBuffer, pair.value);
					}
					break;
				case CORRELATION_DATA:
				case AUTHENTICATION_DATA:
					writeBuffer.writeVarLengthInt(propertyId);
					final byte[] binaryPropValue = ((BinaryProperty) property).value();
					writeBuffer.writeShortBE((short) binaryPropValue.length);
					writeBuffer.writeBytes(binaryPropValue, 0, binaryPropValue.length);
					break;
				default:
					//shouldn't reach here
					throw new EncoderException("Unknown property type: " + propertyType);
			}
		}
		byte[] propertiesBytes = writeBuffer.toArray();
		writeBuffer.reset();
		writeBuffer.writeVarLengthInt(propertiesBytes.length);
		writeBuffer.writeBytes(propertiesBytes);
		return writeBuffer.toArray();
	}

	/**
	 * 编码固定头的第一个字节。
	 * <p>
	 * MQTT 固定头所有「字段 → 字节」的规则都收敛在这里，{@code doEncode} 分派出的
	 * 各 encodeXxxMessage 共用本方法，方法保持包级可见是为了便于测试直接断言字节，
	 * 不要在别处再复制一份同样的位运算。
	 *
	 * @param header MqttFixedHeader
	 * @return 固定头第一个字节
	 */
	static byte getFixedHeaderByte1(MqttFixedHeader header) {
		int ret = 0;
		ret |= header.messageType().value() << 4;
		// dup 只有 PUBLISH(qos > 0) 生效，SUBSCRIBE、UNSUBSCRIBE、PUBREL 的 bit3 为保留位，必须置 0
		if (header.isDup() && header.isDupEffected()) {
			ret |= 0x08;
		}
		ret |= header.qosLevel().value() << 1;
		if (header.isRetain()) {
			ret |= 0x01;
		}
		return (byte) ret;
	}

	private static void writeVariableLengthInt(ByteBuffer buf, int num) {
		do {
			int digit = num & 0x7F;
			num >>>= 7;
			if (num > 0) {
				digit |= 0x80;
			}
			buf.put((byte) digit);
		} while (num > 0);
	}

	private static int getVariableLengthInt(int num) {
		int count = 0;
		do {
			num >>>= 7;
			count++;
		} while (num > 0);
		return count;
	}

	private static void writeEagerUTF8String(FastByteBuffer buf, String s) {
		if (s == null) {
			buf.writeShortBE((short) 0);
		} else {
			byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
			buf.writeShortBE((short) bytes.length);
			buf.writeBytes(bytes);
		}
	}

	private static byte[] encodeStringUtf8(String s) {
		return s.getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * This is the main encoding method.
	 * It's only visible for testing.
	 *
	 * @param ctx     ChannelContext
	 * @param message MQTT message to encode
	 * @return ByteBuf with encoded bytes
	 */
	public ByteBuffer doEncode(ChannelContext ctx, MqttMessage message) {
		switch (message.fixedHeader().messageType()) {
			case CONNECT:
				return encodeConnectMessage(ctx, (MqttConnectMessage) message);
			case CONNACK:
				return encodeConnAckMessage(ctx, (MqttConnAckMessage) message);
			case PUBLISH:
				return encodePublishMessage(ctx, (MqttPublishMessage) message);
			case SUBSCRIBE:
				return encodeSubscribeMessage(ctx, (MqttSubscribeMessage) message);
			case UNSUBSCRIBE:
				return encodeUnSubscribeMessage(ctx, (MqttUnSubscribeMessage) message);
			case SUBACK:
				return encodeSubAckMessage(ctx, (MqttSubAckMessage) message);
			case UNSUBACK:
				if (message instanceof MqttUnSubAckMessage) {
					return encodeUnSubAckMessage(ctx, (MqttUnSubAckMessage) message);
				}
				return encodeMessageWithOnlySingleByteFixedHeaderAndMessageId(message);
			case PUBACK:
			case PUBREC:
			case PUBREL:
			case PUBCOMP:
				return encodePubReplyMessage(ctx, message);
			case DISCONNECT:
			case AUTH:
				return encodeReasonCodePlusPropertiesMessage(ctx, message);
			case PINGREQ:
			case PINGRESP:
				return encodeMessageWithOnlySingleByteFixedHeader(message);
			default:
				throw new IllegalArgumentException("Unknown message type: " + message.fixedHeader().messageType().value());
		}
	}
}
