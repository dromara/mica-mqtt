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
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.message.builder.MqttSubscriptionOption;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.common.MqttPendingQos2Publish;

import java.util.Collections;
import java.util.List;

/**
 * 客户端 session
 *
 * @author L.cm
 */
public interface IMqttClientSession {

	/**
	 * 服务端未声明 Receive Maximum 时的上限，即不做上行限流（spec 3.1.2.11.3）。
	 */
	int DEFAULT_RECEIVE_MAXIMUM = 65535;

	/**
	 * 获取 packetId
	 *
	 * @return packetId
	 */
	int getPacketId();

	/**
	 * 添加订阅
	 *
	 * @param messageId           messageId
	 * @param pendingSubscription MqttPendingSubscription
	 */
	void addPaddingSubscribe(int messageId, MqttPendingSubscription pendingSubscription);

	/**
	 * 获取过程订阅
	 *
	 * @param messageId messageId
	 * @return MqttPendingSubscription
	 */
	MqttPendingSubscription getPaddingSubscribe(int messageId);

	/**
	 * 移除过程订阅
	 *
	 * @param topicFilters topicFilter 集合
	 */
	void removePaddingSubscribes(List<String> topicFilters);

	/**
	 * 删除过程订阅
	 *
	 * @param messageId messageId
	 * @return MqttPendingSubscription
	 */
	MqttPendingSubscription removePaddingSubscribe(int messageId);

	/**
	 * 添加订阅
	 *
	 * @param subscription MqttClientSubscription
	 */
	void addSubscription(MqttClientSubscription subscription);

	/**
	 * 添加启动时的临时订阅
	 *
	 * @param topicFilters    topicFilters
	 * @param qos             MqttQoS
	 * @param messageListener IMqttClientMessageListener
	 */
	default void addSubscriptionList(String[] topicFilters, MqttQoS qos, IMqttClientMessageListener messageListener) {
		addSubscriptionList(topicFilters, MqttSubscriptionOption.from(qos), messageListener);
	}

	/**
	 * 添加启动时的临时订阅
	 *
	 * @param topicFilters    topicFilters
	 * @param option          MqttSubscriptionOption
	 * @param messageListener IMqttClientMessageListener
	 */
	default void addSubscriptionList(String[] topicFilters, MqttSubscriptionOption option, IMqttClientMessageListener messageListener) {
		for (String topicFilter : topicFilters) {
			addSubscription(new MqttClientSubscription(topicFilter, option, messageListener));
		}
	}

	/**
	 * 添加订阅
	 *
	 * @param subscriptionList MqttClientSubscription 集合
	 */
	default void addSubscriptionList(List<MqttClientSubscription> subscriptionList) {
		for (MqttClientSubscription subscription : subscriptionList) {
			addSubscription(subscription);
		}
	}

	/**
	 * 判断是否已经订阅过
	 *
	 * @param clientSubscription MqttClientSubscription
	 * @return 是否已经订阅过
	 */
	boolean isSubscribed(MqttClientSubscription clientSubscription);

	/**
	 * 获取并清除订阅
	 *
	 * @return 订阅集合
	 */
	List<MqttClientSubscription> getSubscriptions();

	/**
	 * 获取匹配的订阅
	 *
	 * @param topicName topicName
	 * @return 订阅信息集合
	 */
	List<MqttClientSubscription> getMatchedSubscription(String topicName);

	/**
	 * 删除订阅过程消息
	 *
	 * @param topicFilters topicFilter 集合
	 */
	void removeSubscriptions(List<String> topicFilters);

	/**
	 * 添加取消订阅过程消息
	 *
	 * @param messageId             messageId
	 * @param pendingUnSubscription MqttPendingUnSubscription
	 */
	void addPaddingUnSubscribe(int messageId, MqttPendingUnSubscription pendingUnSubscription);

	/**
	 * 获取取消订阅过程消息
	 *
	 * @param messageId messageId
	 * @return MqttPendingUnSubscription
	 */
	MqttPendingUnSubscription getPaddingUnSubscribe(int messageId);

	/**
	 * 删除取消订阅过程消息
	 *
	 * @param messageId messageId
	 * @return MqttPendingUnSubscription
	 */
	MqttPendingUnSubscription removePaddingUnSubscribe(int messageId);

	/**
	 * 添加过程消息
	 *
	 * @param messageId      messageId
	 * @param pendingPublish MqttPendingPublish
	 */
	void addPendingPublish(int messageId, MqttPendingPublish pendingPublish);

	/**
	 * 获取过程消息
	 *
	 * @param messageId messageId
	 * @return MqttPendingPublish
	 */
	MqttPendingPublish getPendingPublish(int messageId);

	/**
	 * 删除过程消息
	 *
	 * @param messageId messageId
	 * @return MqttPendingPublish
	 */
	MqttPendingPublish removePendingPublish(int messageId);

	/**
	 * 当前连接上尚未收到终态确认的 QoS1/QoS2 发布数量。
	 *
	 * @return 在途发布数量
	 */
	default int getPendingPublishCount() {
		return 0;
	}

	/**
	 * 获取所有未确认的 QoS1/2 发布消息（会话恢复时按原序续传）。
	 * <p>
	 * 断线重连时用于补发：已发出但未收到 PUBACK/PUBCOMP 的消息不能随旧连接一起消失，
	 * 否则这些消息会永久丢失（spec 4.4 要求重新发送未确认的 PUBLISH）。
	 *
	 * @return 未确认的发布消息列表，不会为 null
	 */
	default List<MqttPendingPublish> getPendingPublishes() {
		return Collections.emptyList();
	}

	/**
	 * 清空在途的 QoS1/QoS2 发布记录（服务端未恢复会话时，旧交换直接结束）。
	 */
	default void clearPendingPublishes() {
	}

	/**
	 * 重置所有在途记录的续发标记（新连接会话恢复前调用），
	 * 让旧连接上尚未续发过的记录可以在本连接上按原阶段续发一次。
	 */
	default void resetPendingPublishResumeState() {
	}

	/**
	 * 获取服务端声明的上行接收上限（Receive Maximum，spec 3.1.2.11.3）。
	 *
	 * @return 接收上限
	 */
	default int getReceiveMaximum() {
		return DEFAULT_RECEIVE_MAXIMUM;
	}

	/**
	 * 设置服务端声明的上行接收上限，每次连接按 CONNACK 重新初始化。
	 *
	 * @param receiveMaximum 接收上限
	 */
	default void setReceiveMaximum(int receiveMaximum) {
	}

	/**
	 * 上行窗口是否还有余量。
	 *
	 * @return 是否还能继续发送 QoS1/QoS2 消息
	 */
	default boolean hasPublishQuota() {
		return true;
	}

	/**
	 * 添加 qos2 过程消息
	 *
	 * @param messageId          messageId
	 * @param pendingQos2Publish MqttPendingQos2Publish
	 */
	void addPendingQos2Publish(int messageId, MqttPendingQos2Publish pendingQos2Publish);

	/**
	 * 获取 qos2 过程消息
	 *
	 * @param messageId messageId
	 * @return MqttPendingQos2Publish
	 */
	MqttPendingQos2Publish getPendingQos2Publish(int messageId);

	/**
	 * 删除 qos2 过程消息
	 *
	 * @param messageId messageId
	 * @return MqttPendingQos2Publish
	 */
	MqttPendingQos2Publish removePendingQos2Publish(int messageId);

	/**
	 * 添加待发送的发布消息到队列（MQTT 未连接成功时）
	 *
	 * @param message MqttPublishMessage
	 */
	boolean addPendingPublishMessage(MqttPublishMessage message);

	/**
	 * 获取并清除所有待发送的发布消息
	 *
	 * @return 待发送的消息列表
	 */
	List<MqttPublishMessage> getAndClearPendingPublishMessages();

	/**
	 * 获取队列中待发送消息的数量
	 *
	 * @return 消息数量
	 */
	int getPendingPublishMessageCount();

	/**
	 * 初始化待发送消息队列
	 *
	 * @param queueSize 队列大小
	 */
	void initPendingPublishQueue(int queueSize);

	/**
	 * 资源清理
	 */
	void clean();

}
