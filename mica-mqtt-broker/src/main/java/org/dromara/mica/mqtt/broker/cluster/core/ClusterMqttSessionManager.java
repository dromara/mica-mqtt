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

package org.dromara.mica.mqtt.broker.cluster.core;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Tio;
import net.dreamlu.mica.net.utils.timer.TimerTaskService;
import org.dromara.mica.mqtt.broker.cluster.message.SubscribeNotifyMessage;
import org.dromara.mica.mqtt.broker.cluster.message.UnsubscribeNotifyMessage;
import org.dromara.mica.mqtt.broker.cluster.store.InflightStore;
import org.dromara.mica.mqtt.broker.cluster.store.SessionStore;
import org.dromara.mica.mqtt.broker.cluster.store.SharedSubStore;
import org.dromara.mica.mqtt.codec.MqttMessageType;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.codes.MqttPubRelReasonCode;
import org.dromara.mica.mqtt.codec.message.MqttMessage;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.codec.message.header.MqttFixedHeader;
import org.dromara.mica.mqtt.codec.message.header.MqttMessageIdVariableHeader;
import org.dromara.mica.mqtt.codec.message.header.MqttPubReplyMessageVariableHeader;
import org.dromara.mica.mqtt.codec.message.header.MqttPublishVariableHeader;
import org.dromara.mica.mqtt.codec.properties.MqttProperties;
import org.dromara.mica.mqtt.core.common.MqttPendingPublish;
import org.dromara.mica.mqtt.core.common.MqttPendingQos2Publish;
import org.dromara.mica.mqtt.core.common.RetryProcessor;
import org.dromara.mica.mqtt.core.common.TopicFilter;
import org.dromara.mica.mqtt.core.common.TopicFilterType;
import org.dromara.mica.mqtt.core.server.model.Message;
import org.dromara.mica.mqtt.core.server.model.PublishBacklogEntry;
import org.dromara.mica.mqtt.core.server.model.Subscribe;
import org.dromara.mica.mqtt.core.server.session.IMqttSessionManager;
import org.dromara.mica.mqtt.core.server.session.MqttSessionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cluster-aware session manager that decorates an underlying {@link IMqttSessionManager}.
 * This class extends the session management capabilities to support MQTT broker clustering by:
 * <ul>
 *   <li>Tracking which cluster node each client is connected to</li>
 *   <li>Synchronizing subscription state across cluster nodes via broadcast messages</li>
 *   <li>Providing unified local + remote subscription lookup for message routing</li>
 *   <li>Coordinating session cleanup when nodes depart the cluster</li>
 *   <li>Persisting session state to V3 storage (P2.1) when wired in</li>
 * </ul>
 *
 * @author L.cm
 * @see IMqttSessionManager
 * @since 1.0.0
 */
public class ClusterMqttSessionManager implements IMqttSessionManager {
	private static final Logger logger = LoggerFactory.getLogger(ClusterMqttSessionManager.class);
	private final IMqttSessionManager delegate;
	private final MqttClusterManager clusterManager;
	/**
	 * 集群 inflight 补发时使用的 QoS1/2 重传策略，与服务端保持一致。
	 */
	private int publishRetryCount = RetryProcessor.DEFAULT_PUBLISH_RETRY_COUNT;
	private int publishRetryIntervalSecs = RetryProcessor.DEFAULT_PUBLISH_RETRY_INTERVAL_SECS;
	/**
	 * clientId → 归属节点 id。
	 * <p>
	 * 本地客户端的归属就是本节点 id；查不到表示「路由未知」。
	 * 归属只存在这一张表里：早先用「远程表 + 本地集合」两张表，
	 * 两张表必须成对更新，中间任何一瞬都可能同时命中或同时落空 ——
	 * 同时命中会把本地客户端误判成远程，消息被转发到别的节点；
	 * 同时落空则形成短暂的路由盲区。单表一次写入即可原子生效。
	 * </p>
	 */
	private final ConcurrentHashMap<String, String> clientNodeMap = new ConcurrentHashMap<>();
	/**
	 * 全量复制（V1）的订阅路由表。
	 * <p>
	 * 每条记录预先解析好 {@link TopicFilter} 并标记是否共享订阅，避免发布热路径上
	 * 对每条订阅重复 {@code new TopicFilter(...)}（构造即解析 filter 字符串）以及
	 * 重复的 {@code startsWith} 判断。
	 * </p>
	 * <p>
	 * 说明：这里与 delegate 的 TrieTopicManager 存在两份订阅表，但暂不能直接用
	 * {@code delegate.searchSubscribe(topic)} 取代——核心 trie 对 {@code $share}/{@code $queue}
	 * 组会随机选一个成员，而集群侧需要每个组的完整候选集来做 shared 派发。彻底去掉本表
	 * 需要先在 {@code IMqttSessionManager} 暴露「不折叠共享组、并带 topicFilter 类型」的检索 API。
	 * </p>
	 */
	private final ConcurrentHashMap<String, ConcurrentHashMap<String, TrackedRoute>> routeSubscriptions
		= new ConcurrentHashMap<>();
	private volatile SessionStore sessionStore;
	private volatile SharedSubStore sharedSubStore;
	private volatile InflightStore inflightStore;
	private volatile long inflightTtlMs;

	/**
	 * 预解析的路由记录：订阅 + 已解析的过滤器 + 是否共享订阅。
	 */
	private static final class TrackedRoute {
		private final Subscribe subscribe;
		private final TopicFilter filter;
		private final boolean shared;

		private TrackedRoute(Subscribe subscribe) {
			this.subscribe = subscribe;
			this.filter = new TopicFilter(subscribe.getTopicFilter());
			this.shared = filter.isShared() || filter.isQueue();
		}
	}

	/**
	 * Constructs a cluster session manager wrapping the specified delegate.
	 *
	 * @param delegate the underlying session manager to which operations are delegated
	 * @param clusterManager the cluster manager for broadcasting synchronization messages
	 */
	public ClusterMqttSessionManager(IMqttSessionManager delegate, MqttClusterManager clusterManager) {
		this.delegate = delegate;
		this.clusterManager = clusterManager;
	}

	/**
	 * 设置集群 inflight 补发使用的 QoS1/2 重传策略，与服务端配置保持一致。
	 *
	 * @param publishRetryCount     重传次数上限
	 * @param publishRetryIntervalSecs 重传间隔（秒）
	 */
	public void setRetryPolicy(int publishRetryCount, int publishRetryIntervalSecs) {
		this.publishRetryCount = publishRetryCount;
		this.publishRetryIntervalSecs = publishRetryIntervalSecs;
	}

	/**
	 * Returns the cluster node identifier where the specified client is connected.
	 * <p>
	 * 本地客户端返回本节点 id，远程客户端返回其所属节点 id；只有「路由未知」的客户端
	 * 才返回 {@code null}。早期实现让本地客户端也返回 {@code null}，调用方无法区分
	 * 「确实在本地」与「路由已失效」，会把消息投给不存在的目标或静默丢弃。
	 * </p>
	 *
	 * @param clientId the client identifier
	 * @return 所属节点 id；路由未知时返回 {@code null}
	 */
	public String getClientNode(String clientId) {
		if (clientId == null) {
			return null;
		}
		return clientNodeMap.get(clientId);
	}

	/**
	 * 客户端是否连接在本节点。
	 *
	 * @param clientId the client identifier
	 * @return {@code true} 表示已知该客户端属于本节点
	 */
	public boolean isLocalClient(String clientId) {
		String node = getClientNode(clientId);
		return node != null && node.equals(clusterManager.getLocalNodeId());
	}

	/**
	 * 客户端是否连接在其它节点。
	 *
	 * @param clientId the client identifier
	 * @return {@code true} 表示已知该客户端属于其它节点
	 */
	public boolean isRemoteClient(String clientId) {
		String node = getClientNode(clientId);
		return node != null && !node.equals(clusterManager.getLocalNodeId());
	}

	/**
	 * Registers a remote client as being connected to a specific cluster node.
	 *
	 * @param clientId the client identifier
	 * @param nodeId the identifier of the node where the client is connected
	 */
	public void registerRemoteClient(String clientId, String nodeId) {
		clientNodeMap.put(clientId, nodeId);
		logger.debug("[Cluster] Registered remote client: {} -> node: {}", clientId, nodeId);
	}

	/**
	 * Marks a client as locally owned.
	 *
	 * @param clientId the client that connected to this node
	 */
	public void markLocalClient(String clientId) {
		clientNodeMap.put(clientId, clusterManager.getLocalNodeId());
	}

	@Override
	public boolean isPersistentSession(String clientId) {
		// 持久标志由本地会话管理器按协议判定（3.1.1：Clean Session = false；
		// MQTT 5.0：Session Expiry Interval > 0），这里不能再用"过期时长 != 0"反推，
		// 否则永久会话（时长归一化为 0）会被当成非持久会话。
		return clientId != null && delegate.isPersistentSession(clientId);
	}

	public void markRemoteClientOffline(String clientId) {
		logger.debug("[Cluster] Preserved persistent offline session route: client={}", clientId);
	}

	/**
	 * Applies a session ownership change while preserving the fully replicated
	 * subscription routes on every node.
	 */
	public void applySessionMigration(String clientId, String newOwnerNodeId) {
		if (clientId == null || newOwnerNodeId == null) {
			return;
		}
		if (clusterManager.getLocalNodeId().equals(newOwnerNodeId)) {
			markLocalClient(clientId);
		} else {
			registerRemoteClient(clientId, newOwnerNodeId);
			if (sessionStore != null) {
				sessionStore.delete(clientId);
			}
		}
	}

	/**
	 * Removes a remote client registration and cleans up its session.
	 *
	 * @param clientId the client identifier
	 * @deprecated use {@link #removeRemoteClient(String, String)} so that a delayed
	 * disconnect cannot wipe a replacement session.
	 */
	@Deprecated
	public void removeRemoteClient(String clientId) {
		String node = clientNodeMap.remove(clientId);
		Map<String, TrackedRoute> removed = routeSubscriptions.remove(clientId);
		delegate.remove(clientId);
		removeSharedMembership(removed, clientId);
		logger.debug("[Cluster] Removed remote client: {} from node: {}", clientId, node);
	}

	/**
	 * Removes a remote session only if the disconnect still belongs to its owner.
	 * A delayed disconnect from a previous node must not remove a replacement session.
	 *
	 * @param clientId the client identifier
	 * @param nodeId the node sending the disconnect
	 */
	public void removeRemoteClient(String clientId, String nodeId) {
		// lambda 内只记录结论，真正的清理放到锁外执行（delegate.remove / 共享组更新都可能有副作用）。
		AtomicBoolean owned = new AtomicBoolean(false);
		clientNodeMap.computeIfPresent(clientId, (id, owner) -> {
			if (!owner.equals(nodeId)) {
				// 迟到的下线通知：归属已易主，不能动新会话
				return owner;
			}
			owned.set(true);
			return null;
		});
		if (!owned.get()) {
			return;
		}
		// 订阅副本要随会话一起失效：留在路由表里的话，本机发布时会把它当成本地订阅者投递。
		Map<String, TrackedRoute> removed = routeSubscriptions.remove(clientId);
		removeSharedMembership(removed, clientId);
		// A new local CONNECT may precede its asynchronous online notification.
		if (!clusterManager.hasLocalClient(clientId)) {
			delegate.remove(clientId);
		}
	}

	/**
	 * Marks a client as local and returns its previous remote owner, if any.
	 *
	 * @param clientId the client identifier
	 * @return the previous remote node
	 */
	public String registerLocalClient(String clientId) {
		String previous = clientNodeMap.get(clientId);
		// 只在归属确实换人时返回远端属主：本地客户端的归属本来就是本节点
		if (previous != null && previous.equals(clusterManager.getLocalNodeId())) {
			return null;
		}
		markLocalClient(clientId);
		return previous;
	}

	/**
	 * Clears the local connection state of a client whose ownership has been handed
	 * over to another node, keeping the replicated subscriptions intact.
	 * <p>
	 * The subscriptions of a remote client are replicated on every node (V1 full
	 * replication); they are what tells this node to forward the client's messages
	 * to its owner. Only the connection state (unacknowledged QoS messages, packet
	 * id counter) belongs to the connection that just went away.
	 * </p>
	 *
	 * @param clientId the client identifier
	 */
	public void removeLocalSessionState(String clientId) {
		delegate.removeSessionState(clientId);
	}

	/**
	 * Clears all clients and their subscriptions associated with a departing node.
	 *
	 * @param nodeId the identifier of the node that has left the cluster
	 */
	public void clearNodeClientsAndSubscriptions(String nodeId) {
		if (nodeId == null || nodeId.equals(clusterManager.getLocalNodeId())) {
			// 本节点的客户端不随「节点离开」清理：本地连接还活着
			return;
		}
		clientNodeMap.entrySet().removeIf(entry -> {
			if (entry.getValue().equals(nodeId)) {
				Map<String, TrackedRoute> removed = routeSubscriptions.remove(entry.getKey());
				delegate.remove(entry.getKey());
				removeSharedMembership(removed, entry.getKey());
				return true;
			}
			return false;
		});
	}

	/**
	 * Synchronizes remote subscriptions from a client connected to another node.
	 * <p>
	 * V1 全量复制方案：所有远程订阅都添加到本地 TrieTopicManager，
	 * 保证各节点订阅状态完全一致，searchAllSubscribe 可查到所有订阅者。
	 * </p>
	 *
	 * @param clientId the client identifier
	 * @param nodeId the identifier of the node where the client is connected
	 * @param subscriptions the list of subscriptions to synchronize
	 */
	public void syncRemoteSubscriptions(String clientId, String nodeId, List<Subscribe> subscriptions) {
		registerRemoteClient(clientId, nodeId);
		if (subscriptions == null || subscriptions.isEmpty()) {
			return;
		}
		for (Subscribe sub : subscriptions) {
			delegate.addSubscribe(new TopicFilter(sub.getTopicFilter()), clientId, sub.getMqttQoS(), sub.isNoLocal(),
				sub.isRetainAsPublished(), sub.getRetainHandling(), sub.getSubscriptionId());
			Subscribe tracked = copySubscription(sub);
			tracked.setClientId(clientId);
			trackSubscription(tracked);
			updateSharedGroupOnSubscribe(sub.getTopicFilter(), clientId);
			logger.debug("[Cluster] Synced remote subscription: client={}, topic={}, node={}",
				clientId, sub.getTopicFilter(), nodeId);
		}
	}

	/**
	 * Removes synchronized subscriptions for a remote client.
	 *
	 * @param clientId the client identifier
	 * @param topics the list of topics to unsubscribe from
	 */
	public void removeRemoteSubscriptions(String clientId, List<String> topics) {
		for (String topic : topics) {
			delegate.removeSubscribe(topic, clientId);
			removeTrackedSubscription(clientId, topic);
			updateSharedGroupOnUnsubscribe(topic, clientId);
			logger.debug("[Cluster] Removed remote subscription: client={}, topic={}", clientId, topic);
		}
	}

	@Override
	public boolean addSubscribe(TopicFilter topicFilter, String clientId, int mqttQoS, boolean noLocal,
								boolean retainAsPublished, int retainHandling) {
		return addSubscribe(topicFilter, clientId, mqttQoS, noLocal, retainAsPublished, retainHandling, 0);
	}

	@Override
	public boolean addSubscribe(TopicFilter topicFilter, String clientId, int mqttQoS, boolean noLocal,
								boolean retainAsPublished, int retainHandling, int subscriptionId) {
		boolean newSubscription = delegate.addSubscribe(topicFilter, clientId, mqttQoS, noLocal,
			retainAsPublished, retainHandling, subscriptionId);
		if (!newSubscription) {
			// delegate 返回 false 表示订阅已存在、未发生变化（MQTT 允许重复 SUBSCRIBE 同一 topicFilter）。
			// 此时不应重复广播订阅给集群，否则其它节点的 shared 组会收到重复通知，
			// 导致路由表重复更新或共享订阅派发异常。
			return false;
		}
		Subscribe subscribe = new Subscribe(topicFilter.getTopic(), clientId, mqttQoS, noLocal,
			retainAsPublished, retainHandling, subscriptionId);
		trackSubscription(subscribe);
		afterSubscribe(topicFilter, clientId, subscribe);
		return true;
	}

	private void afterSubscribe(TopicFilter topicFilter, String clientId, Subscribe subscribe) {
		if (clusterManager.isClusterEnabled()) {
			SubscribeNotifyMessage notifyMessage = new SubscribeNotifyMessage();
			notifyMessage.setClientId(clientId);
			notifyMessage.setNodeId(clusterManager.getLocalNodeId());
			notifyMessage.setSubscriptions(Collections.singletonList(subscribe));

			logger.debug("[Cluster] Broadcasting subscription: client={}, topic={}, node={}",
				clientId, topicFilter.getTopic(), clusterManager.getLocalNodeId());

			clusterManager.broadcast(notifyMessage);
		}

		// V3 shared-subscription persistence (P2.2): add this member to the
		// persistent group snapshot so a backup can recover membership.
		updateSharedGroupOnSubscribe(topicFilter.getTopic(), clientId);

		// V3 session persistence (P2.1): record the new subscription state so a
		// future takeover can recover it.
		persistSession(clientId);
	}

	@Override
	public void removeSubscribe(String topicFilter, String clientId) {
		delegate.removeSubscribe(topicFilter, clientId);
		removeTrackedSubscription(clientId, topicFilter);

		if (clusterManager.isClusterEnabled()) {
			UnsubscribeNotifyMessage notifyMessage = new UnsubscribeNotifyMessage();
			notifyMessage.setClientId(clientId);
			notifyMessage.setNodeId(clusterManager.getLocalNodeId());
			notifyMessage.setTopics(Collections.singletonList(topicFilter));
			clusterManager.broadcast(notifyMessage);
		}

		// V3 shared-subscription persistence: drop this member from the group.
		updateSharedGroupOnUnsubscribe(topicFilter, clientId);

		// V3 session persistence: refresh the persisted session so the latest
		// subscription set is on disk.
		persistSession(clientId);
	}

	/**
	 * Updates the persistent shared-subscription group when a new member joins.
	 */
	private void updateSharedGroupOnSubscribe(String topicFilter, String clientId) {
		if (sharedSubStore == null) {
			return;
		}
		if (topicFilter == null) {
			return;
		}
		String groupName = extractGroupName(topicFilter);
		if (groupName == null) {
			return;
		}
		String underlyingTopic = extractUnderlyingTopic(topicFilter);
		while (true) {
			SharedSubStore.SharedSubGroup current = sharedSubStore.get(groupName, underlyingTopic);
			long version = current == null ? 0L : current.getVersion();
			List<String> members = new ArrayList<>();
			if (current != null && current.getMembers() != null) {
				members.addAll(current.getMembers());
			}
			if (!members.contains(clientId)) {
				members.add(clientId);
			}
			String[] owners = selectSharedGroupOwners(groupName, underlyingTopic, members);
			SharedSubStore.SharedSubGroup updated = new SharedSubStore.SharedSubGroup(
				groupName, underlyingTopic, members,
				owners[0], owners[1],
				version + 1, System.currentTimeMillis());
			if (sharedSubStore.updateIfVersion(updated, version)) {
				return;
			}
		}
	}

	/**
	 * Updates the persistent shared-subscription group when a member leaves.
	 * If the group becomes empty, the group record is deleted.
	 */
	private void updateSharedGroupOnUnsubscribe(String topicFilter, String clientId) {
		if (sharedSubStore == null) {
			return;
		}
		if (topicFilter == null) {
			return;
		}
		String groupName = extractGroupName(topicFilter);
		if (groupName == null) {
			return;
		}
		String underlyingTopic = extractUnderlyingTopic(topicFilter);
		while (true) {
			SharedSubStore.SharedSubGroup current = sharedSubStore.get(groupName, underlyingTopic);
			if (current == null || current.getMembers() == null || !current.getMembers().contains(clientId)) {
				return;
			}
			List<String> members = new ArrayList<>(current.getMembers());
			members.remove(clientId);
			if (members.isEmpty()) {
				if (sharedSubStore.deleteIfVersion(groupName, underlyingTopic, current.getVersion())) {
					return;
				}
			} else {
				String[] owners = selectSharedGroupOwners(groupName, underlyingTopic, members);
				SharedSubStore.SharedSubGroup updated = new SharedSubStore.SharedSubGroup(
					groupName, current.getTopicFilter(), members,
					owners[0], owners[1],
					current.getVersion() + 1, System.currentTimeMillis());
				if (sharedSubStore.updateIfVersion(updated, current.getVersion())) {
					return;
				}
			}
		}
	}

	private String[] selectSharedGroupOwners(String groupName, String topicFilter, List<String> members) {
		Set<String> nodes = new TreeSet<>();
		for (String member : members) {
			String node = clientNodeMap.get(member);
			nodes.add(node == null ? clusterManager.getLocalNodeId() : node);
		}
		if (nodes.isEmpty()) {
			return new String[]{null, null};
		}
		List<String> ordered = new ArrayList<>(nodes);
		int ownerIndex = Math.floorMod((groupName + '\u0000' + topicFilter).hashCode(), ordered.size());
		String owner = ordered.get(ownerIndex);
		String backup = ordered.size() > 1 ? ordered.get((ownerIndex + 1) % ordered.size()) : null;
		return new String[]{owner, backup};
	}

	private void removeSharedMembership(Map<String, TrackedRoute> subscriptions, String clientId) {
		if (subscriptions == null) {
			return;
		}
		for (TrackedRoute route : subscriptions.values()) {
			updateSharedGroupOnUnsubscribe(route.subscribe.getTopicFilter(), clientId);
		}
	}

	private static String extractGroupName(String topicFilter) {
		if (topicFilter.startsWith(TopicFilterType.SHARE_GROUP_PREFIX)) {
			return TopicFilterType.getShareGroupName(topicFilter);
		}
		if (topicFilter.startsWith(TopicFilterType.SHARE_QUEUE_PREFIX)) {
			return "$queue";
		}
		return null;
	}

	private static String extractUnderlyingTopic(String topicFilter) {
		// $share/<group>/<topic>  ->  <topic>
		// $queue/<topic>          ->  <topic>
		if (topicFilter.startsWith(TopicFilterType.SHARE_GROUP_PREFIX)) {
			String withoutPrefix = topicFilter.substring(TopicFilterType.SHARE_GROUP_PREFIX.length());
			int slash = withoutPrefix.indexOf('/');
			if (slash < 0) {
				return withoutPrefix;
			}
			return withoutPrefix.substring(slash + 1);
		}
		if (topicFilter.startsWith(TopicFilterType.SHARE_QUEUE_PREFIX)) {
			return topicFilter.substring(TopicFilterType.SHARE_QUEUE_PREFIX.length());
		}
		return topicFilter;
	}

	/**
	 * Persists the current local subscriptions of a client to the V3 session store.
	 * <p>
	 * No-op when storage is disabled or when the client is registered as remote
	 * (a remote client's subscriptions live on its owning node, not here).
	 * </p>
	 */
	private void persistSession(String clientId) {
		if (sessionStore == null) {
			return;
		}
		String ownerNode = clientNodeMap.get(clientId);
		if (ownerNode != null && !ownerNode.equals(clusterManager.getLocalNodeId())) {
			// Remote client — do not persist; its state lives on the owning node.
			return;
		}
		List<Subscribe> subs = delegate.getSubscriptions(clientId);
		SessionStore.Session session = new SessionStore.Session(
			clientId, subs, delegate.isCleanStart(clientId),
			delegate.getSessionExpiryInterval(clientId), clusterManager.getLocalNodeId());
		sessionStore.save(clientId, session);
	}

	/**
	 * Wires the V3 session store.  When set, subscription add/remove operations
	 * refresh the persistent session snapshot for the affected client.
	 *
	 * @param sessionStore the session store; may be {@code null} to disable
	 */
	public void setSessionStore(SessionStore sessionStore) {
		this.sessionStore = sessionStore;
		if (sessionStore == null) {
			return;
		}
		for (SessionStore.Session session : sessionStore.loadAll()) {
			// A clean session that survived only because the process crashed must not
			// become an offline session after restart.
			if (session.isCleanSession()) {
				sessionStore.delete(session.getClientId());
				continue;
			}
			restoreLocalSession(session);
		}
	}

	/**
	 * Wires the V3 shared-subscription store.  When set, subscribe/unsubscribe
	 * operations update the persistent group membership.
	 *
	 * @param sharedSubStore the shared-sub store; may be {@code null} to disable
	 */
	public void setSharedSubStore(SharedSubStore sharedSubStore) {
		this.sharedSubStore = sharedSubStore;
	}

	public void setInflightStore(InflightStore inflightStore, long inflightTtlMs) {
		this.inflightStore = inflightStore;
		this.inflightTtlMs = inflightTtlMs;
	}

	/**
	 * Returns the live clientId→node mapping.  Used by the cluster manager to
	 * find the previous owner of a session during takeover.
	 * <p>
	 * 包含本地客户端（归属为本节点 id）与远程客户端（归属为属主节点 id）；
	 * 查不到的客户端表示「路由未知」。
	 * </p>
	 *
	 * @return the live mapping of clientId to its owning node id
	 */
	public ConcurrentHashMap<String, String> getClientNodeMap() {
		return clientNodeMap;
	}

	/**
	 * Restores a persisted session into the live local subscription table after
	 * a successful cross-node takeover. This method deliberately avoids emitting
	 * subscribe broadcasts because peers already hold the full replicated route;
	 * the subsequent session-migrated notification only changes its owner node.
	 *
	 * @param session the persisted session returned by the previous owner
	 */
	public void restoreLocalSession(SessionStore.Session session) {
		if (session == null || session.getClientId() == null) {
			return;
		}
		markLocalClient(session.getClientId());
		// 能落到 sessionStore 的都是断开后仍然保留的会话，这里按持久会话恢复，
		// 过期时长为 0 表示永久保留。
		long expirySeconds = session.getSessionExpirySeconds();
		int normalisedExpiry = (expirySeconds <= 0L || expirySeconds >= MqttSessionState.NEVER_EXPIRE_SECONDS)
			? 0
			: (int) expirySeconds;
		delegate.bindSession(session.getClientId(), null, session.isCleanSession(), true, normalisedExpiry);
		List<Subscribe> subscriptions = session.getSubscriptions();
		if (subscriptions == null) {
			return;
		}
		for (Subscribe subscribe : subscriptions) {
			delegate.addSubscribe(new TopicFilter(subscribe.getTopicFilter()), session.getClientId(),
				subscribe.getMqttQoS(), subscribe.isNoLocal(), subscribe.isRetainAsPublished(),
				subscribe.getRetainHandling(), subscribe.getSubscriptionId());
			Subscribe restored = copySubscription(subscribe);
			restored.setClientId(session.getClientId());
			trackSubscription(restored);
			// 共享订阅要同步持久化组成员：恢复路径若漏掉，H2 shared_sub: 的
			// owner/backup/members 就感知不到这个被接管的客户端
			updateSharedGroupOnSubscribe(subscribe.getTopicFilter(), session.getClientId());
		}
	}

	@Override
	public Byte searchSubscribe(String topicName, String clientId) {
		return delegate.searchSubscribe(topicName, clientId);
	}

	@Override
	public List<Subscribe> searchSubscribe(String topic) {
		if (!clusterManager.isClusterEnabled()) {
			return delegate.searchSubscribe(topic);
		}
		List<Subscribe> matches = findMatchingSubscriptions(topic, false, false);
		Map<String, Subscribe> byClient = new LinkedHashMap<>();
		for (Subscribe sub : matches) {
			Subscribe current = byClient.get(sub.getClientId());
			if (current == null) {
				byClient.put(sub.getClientId(), copySubscription(sub));
			} else {
				mergeSubscription(current, sub);
			}
		}
		return new ArrayList<>(byClient.values());
	}

	/**
	 * Returns all subscriptions for a topic, including those from remote cluster nodes.
	 * <p>
	 * Unlike {@link #searchSubscribe(String)} which filters to local subscriptions only,
	 * this method returns the complete set of subscribers across the entire cluster.
	 * </p>
	 *
	 * @param topic the topic to search subscriptions for
	 * @return the list of all subscribers, or null if no subscriptions exist
	 */
	public List<Subscribe> searchAllSubscribe(String topic) {
		return findMatchingSubscriptions(topic, true, true);
	}

	/**
	 * 按 topic 匹配路由表。
	 * <p>
	 * 过滤条件全部走预解析字段：{@link TrackedRoute#filter} 与 {@link TrackedRoute#shared}，
	 * 因此不再是「每匹配一条就 new TopicFilter + 重新解析」，只保留每个命中客户端一份
	 * {@link Subscribe} 拷贝（调用方可能会合并/修改）。
	 * </p>
	 *
	 * @param topic         发布的 topic
	 * @param includeRemote 是否包含远程客户端
	 * @param includeShared 是否包含共享订阅（{@code $share}/{@code $queue}）
	 * @return 命中的订阅
	 */
	private List<Subscribe> findMatchingSubscriptions(String topic, boolean includeRemote, boolean includeShared) {
		List<Subscribe> matches = new ArrayList<>();
		for (Map.Entry<String, ConcurrentHashMap<String, TrackedRoute>> entry : routeSubscriptions.entrySet()) {
			String clientId = entry.getKey();
			if (!includeRemote && isRemoteClient(clientId)) {
				continue;
			}
			for (TrackedRoute route : entry.getValue().values()) {
				if (!includeShared && route.shared) {
					continue;
				}
				if (route.filter.match(topic)) {
					matches.add(copySubscription(route.subscribe));
				}
			}
		}
		return matches;
	}

	/**
	 * 丢弃某个客户端在本节点的在途消息（QoS 1/2 持久记录）。
	 * <p>
	 * 客户端声明新建会话（Clean Start = 1）时，旧会话的在途消息整体作废，
	 * 不能在重连后被回放（spec 3.1.2.11.2）。
	 *
	 * @param clientId 客户端 ID
	 */
	public void discardInflight(String clientId) {
		if (clientId == null || inflightStore == null) {
			return;
		}
		List<InflightStore.InflightEntry> entries = inflightStore.listByClient(clientId);
		for (InflightStore.InflightEntry entry : entries) {
			if (entry != null) {
				inflightStore.remove(clientId, entry.getPacketId());
			}
		}
	}

	/**
	 * 丢弃某个客户端在本节点的会话副本：订阅路由、在途消息与持久化记录整体作废。
	 * <p>
	 * 用于"新建会话"场景：旧会话的订阅不能在新会话里复活，
	 * 否则客户端会收到自己没有订阅的主题的消息。
	 * <p>
	 * 注意：只用于其它节点持有的会话副本；本节点新建立的会话不能走这里，
	 * 否则会把客户端刚订阅的主题一并清掉。
	 *
	 * @param clientId 客户端 ID
	 */
	public void discardSessionCopies(String clientId) {
		if (clientId == null) {
			return;
		}
		// 逐条移除订阅副本（IMqttSessionManager 只提供按过滤器移除的入口）
		for (Subscribe subscribe : delegate.getSubscriptions(clientId)) {
			if (subscribe != null && subscribe.getTopicFilter() != null) {
				delegate.removeSubscribe(subscribe.getTopicFilter(), clientId);
			}
		}
		routeSubscriptions.remove(clientId);
		discardInflight(clientId);
		if (sessionStore != null) {
			sessionStore.delete(clientId);
		}
	}

	private void trackSubscription(Subscribe subscribe) {
		if (subscribe == null || subscribe.getClientId() == null || subscribe.getTopicFilter() == null) {
			return;
		}
		Subscribe copy = copySubscription(subscribe);
		routeSubscriptions.computeIfAbsent(subscribe.getClientId(), key -> new ConcurrentHashMap<>())
			.put(subscribe.getTopicFilter(), new TrackedRoute(copy));
	}

	private void removeTrackedSubscription(String clientId, String topicFilter) {
		ConcurrentHashMap<String, TrackedRoute> subscriptions = routeSubscriptions.get(clientId);
		if (subscriptions == null) {
			return;
		}
		subscriptions.remove(topicFilter);
		if (subscriptions.isEmpty()) {
			routeSubscriptions.remove(clientId, subscriptions);
		}
	}

	private static Subscribe copySubscription(Subscribe source) {
		return new Subscribe(source.getTopicFilter(), source.getClientId(), source.getMqttQoS(),
			source.isNoLocal(), source.isRetainAsPublished(), source.getRetainHandling(), source.getSubscriptionId());
	}

	private static void mergeSubscription(Subscribe target, Subscribe source) {
		target.setMqttQoS(Math.max(target.getMqttQoS(), source.getMqttQoS()));
		target.setNoLocal(target.isNoLocal() && source.isNoLocal());
		target.setRetainAsPublished(target.isRetainAsPublished() || source.isRetainAsPublished());
		if (target.getSubscriptionId() == 0) {
			target.setSubscriptionId(source.getSubscriptionId());
		}
	}

	/**
	 * Returns the subscriptions for a specific client from the underlying session manager.
	 *
	 * @param clientId the client identifier
	 * @return the list of subscriptions for the client, or null if none exist
	 */
	public List<Subscribe> getClientSubscriptions(String clientId) {
		return delegate.getSubscriptions(clientId);
	}

	/**
	 * Returns the complete state of client→node mappings for the whole cluster
	 * (local clients resolved to this node plus all remote mappings).
	 * <p>
	 * This map is used during state synchronization when a new node joins the cluster.
	 * </p>
	 *
	 * @return a snapshot of the client-to-node mapping
	 */
	public Map<String, String> getStateClientNodeMap() {
		return new HashMap<>(clientNodeMap);
	}

	/**
	 * Performs a full state synchronization from a joining node.
	 * <p>
	 * This populates the remote client registry and recreates all subscriptions
	 * from the synchronized state data.
	 * </p>
	 * <p>
	 * 对端给的归属只是参考：本节点此刻正连着的客户端，归属以本节点为准。
	 * 否则一次滞后的状态同步就会把本地连接改判成远程 —— 消息被转发到别的节点，
	 * 本地持久会话记录也会被删掉。
	 * </p>
	 *
	 * @param remoteClientNodeMap the client-to-node mapping to synchronize
	 * @param subscriptionMap the client-to-subscriptions mapping to synchronize
	 */
	public void syncFullState(Map<String, String> remoteClientNodeMap, Map<String, List<Subscribe>> subscriptionMap) {
		if (remoteClientNodeMap == null) {
			return;
		}
		String localNodeId = clusterManager.getLocalNodeId();
		for (Map.Entry<String, String> entry : remoteClientNodeMap.entrySet()) {
			String clientId = entry.getKey();
			String owner = entry.getValue();
			if (localNodeId.equals(owner)) {
				// 对端认为这个客户端归本节点：本地没记录时补登记为本地
				if (!localNodeId.equals(this.clientNodeMap.get(clientId))) {
					markLocalClient(clientId);
				}
				continue;
			}
			if (localNodeId.equals(this.clientNodeMap.get(clientId))) {
				// 本节点正连着这个客户端，归属以本节点为准，不接受对端的覆盖
				continue;
			}
			registerRemoteClient(clientId, owner);
			if (sessionStore != null) {
				sessionStore.delete(clientId);
			}
		}
		if (subscriptionMap == null) {
			return;
		}
		for (Map.Entry<String, List<Subscribe>> entry : subscriptionMap.entrySet()) {
			if (entry.getValue() == null) {
				continue;
			}
			// 本节点正连着的客户端，订阅以本地为准，不接受对端快照覆盖
			if (localNodeId.equals(this.clientNodeMap.get(entry.getKey()))) {
				continue;
			}
			for (Subscribe sub : entry.getValue()) {
				// 与 syncRemoteSubscriptions / restoreLocalSession 等恢复路径一致：
				// 显式传 subscriptionId，避免 MQTT 5 Subscription Identifier 在状态同步后退化为 0，
				// 与本地路由表中带真实 subscriptionId 的 TrackedRoute 产生分歧
				delegate.addSubscribe(new TopicFilter(sub.getTopicFilter()), entry.getKey(), sub.getMqttQoS(), sub.isNoLocal(),
					sub.isRetainAsPublished(), sub.getRetainHandling(), sub.getSubscriptionId());
				Subscribe tracked = copySubscription(sub);
				tracked.setClientId(entry.getKey());
				trackSubscription(tracked);
				updateSharedGroupOnSubscribe(sub.getTopicFilter(), entry.getKey());
			}
		}
	}

	@Override
	public List<Subscribe> getSubscriptions(String clientId) {
		return delegate.getSubscriptions(clientId);
	}

	@Override
	public void addPendingPublish(String clientId, int messageId, MqttPendingPublish pendingPublish) {
		delegate.addPendingPublish(clientId, messageId, pendingPublish);
		storePendingPublish(clientId, messageId, pendingPublish);
	}

	@Override
	public boolean tryAddPendingPublish(String clientId, int messageId, MqttPendingPublish pendingPublish) {
		if (!delegate.tryAddPendingPublish(clientId, messageId, pendingPublish)) {
			return false;
		}
		storePendingPublish(clientId, messageId, pendingPublish);
		return true;
	}

	private void storePendingPublish(String clientId, int messageId, MqttPendingPublish pendingPublish) {
		if (inflightStore != null && pendingPublish != null && pendingPublish.getMessage() != null) {
			long expireAt = inflightTtlMs > 0L ? System.currentTimeMillis() + inflightTtlMs : 0L;
			inflightStore.put(clientId, messageId, expireAt,
				pendingPublish.getMessage().variableHeader().topicName(), pendingPublish.getMessage().payload(),
				pendingPublish.getMessage().fixedHeader().qosLevel().value());
		}
	}

	@Override
	public MqttPendingPublish getPendingPublish(String clientId, int messageId) {
		return delegate.getPendingPublish(clientId, messageId);
	}

	@Override
	public void removePendingPublish(String clientId, int messageId) {
		delegate.removePendingPublish(clientId, messageId);
		if (inflightStore != null) {
			inflightStore.remove(clientId, messageId);
		}
	}

	@Override
	public void markPendingPublishPubRel(String clientId, int messageId) {
		delegate.markPendingPublishPubRel(clientId, messageId);
		if (inflightStore != null) {
			inflightStore.updatePhase(clientId, messageId, InflightStore.PHASE_PUBREL);
		}
	}

	/**
	 * Replays durable QoS 1/2 PUBLISH records after a client reconnects. The
	 * original packet identifier is preserved and DUP is set as required by MQTT.
	 *
	 * @param context the newly connected client channel
	 * @param clientId the reconnecting client identifier
	 * @param taskService timer used for subsequent retransmissions
	 * @return number of PUBLISH/PUBREL packets submitted to the channel
	 */
	public int replayInflight(ChannelContext context, String clientId, TimerTaskService taskService) {
		if (clientId == null || inflightStore == null) {
			return 0;
		}
		return replayInflight(context, clientId, inflightStore.listByClient(clientId), taskService);
	}

	/**
	 * Replays records supplied by a previous cluster owner during session takeover.
	 */
	public int replayInflight(ChannelContext context, String clientId,
						  List<InflightStore.InflightEntry> entries, TimerTaskService taskService) {
		if (context == null || context.isClosed() || clientId == null || taskService == null) {
			return 0;
		}
		List<InflightStore.InflightEntry> clientEntries = new ArrayList<>();
		if (entries != null) {
			for (InflightStore.InflightEntry entry : entries) {
				if (entry != null && clientId.equals(entry.getClientId())) {
					clientEntries.add(entry);
				}
			}
		}
		List<MqttMessage> messages = restoreInflight(clientEntries, System.currentTimeMillis());
		int replayed = 0;
		for (MqttMessage message : messages) {
			int packetId = getPacketId(message);
			MqttPendingPublish pending = delegate.getPendingPublish(clientId, packetId);
			if (pending == null) {
				continue;
			}
			if (message.fixedHeader().messageType() == MqttMessageType.PUBREL) {
				pending.startPubRelRetransmissionTimer(taskService, context);
			} else {
				pending.startPublishRetransmissionTimer(taskService, context);
			}
			if (Tio.send(context, message)) {
				replayed++;
			}
		}
		return replayed;
	}

	private static int getPacketId(MqttMessage message) {
		if (message.variableHeader() instanceof MqttPublishVariableHeader) {
			return ((MqttPublishVariableHeader) message.variableHeader()).packetId();
		}
		return ((MqttMessageIdVariableHeader) message.variableHeader()).messageId();
	}

	/**
	 * Rebuilds the in-memory pending table from durable records. Kept package
	 * visible so the packet-id, expiry and DUP semantics can be unit-tested
	 * without opening a network channel.
	 */
	List<MqttMessage> restoreInflight(List<InflightStore.InflightEntry> entries, long nowMs) {
		List<MqttMessage> messages = new ArrayList<>();
		if (entries == null) {
			return messages;
		}
		for (InflightStore.InflightEntry entry : entries) {
			if (entry == null || entry.getClientId() == null) {
				continue;
			}
			if (entry.getExpireAt() > 0 && entry.getExpireAt() <= nowMs) {
				if (inflightStore != null) {
					inflightStore.remove(entry.getClientId(), entry.getPacketId());
				}
				continue;
			}
			if (entry.getPacketId() < 1 || entry.getPacketId() > 65_535
				|| (entry.getQos() != MqttQoS.QOS1.value() && entry.getQos() != MqttQoS.QOS2.value())
				|| (entry.getPhase() != InflightStore.PHASE_PUBLISH && entry.getPhase() != InflightStore.PHASE_PUBREL)
				|| (entry.getPhase() == InflightStore.PHASE_PUBREL && entry.getQos() != MqttQoS.QOS2.value())
				|| entry.getTopic() == null || entry.getPayload() == null) {
				logger.warn("[Cluster] Ignoring invalid inflight record clientId={} packetId={} qos={}",
					entry.getClientId(), entry.getPacketId(), entry.getQos());
				continue;
			}
			MqttPendingPublish existing = delegate.getPendingPublish(entry.getClientId(), entry.getPacketId());
			if (existing != null) {
				existing.onPubAckReceived();
				existing.onPubCompReceived();
			}
			MqttQoS qos = MqttQoS.valueOf(entry.getQos());
			MqttPublishMessage message = MqttPublishMessage.builder()
				.topicName(entry.getTopic())
				.payload(entry.getPayload())
				.qos(qos)
				.isDup(true)
				.messageId(entry.getPacketId())
				.build();
			MqttPendingPublish pending = new MqttPendingPublish(message, qos);
			pending.setRetryPolicy(this.publishRetryCount, this.publishRetryIntervalSecs);
			MqttMessage replayMessage = message;
			if (entry.getPhase() == InflightStore.PHASE_PUBREL) {
				MqttFixedHeader fixedHeader = new MqttFixedHeader(
					MqttMessageType.PUBREL, true, MqttQoS.QOS1, false, 0);
				MqttPubReplyMessageVariableHeader variableHeader = new MqttPubReplyMessageVariableHeader(
					entry.getPacketId(), MqttPubRelReasonCode.SUCCESS.value(), MqttProperties.NO_PROPERTIES);
				replayMessage = new MqttMessage(fixedHeader, variableHeader);
				pending.setPubRelMessage(replayMessage);
			}
			delegate.addPendingPublish(entry.getClientId(), entry.getPacketId(), pending);
			if (inflightStore != null) {
				inflightStore.put(entry);
			}
			messages.add(replayMessage);
		}
		return messages;
	}

	@Override
	public void addPendingQos2Publish(String clientId, int messageId, MqttPendingQos2Publish pendingQos2Publish) {
		delegate.addPendingQos2Publish(clientId, messageId, pendingQos2Publish);
	}

	@Override
	public MqttPendingQos2Publish getPendingQos2Publish(String clientId, int messageId) {
		return delegate.getPendingQos2Publish(clientId, messageId);
	}

	@Override
	public void removePendingQos2Publish(String clientId, int messageId) {
		delegate.removePendingQos2Publish(clientId, messageId);
	}

	@Override
	public int getPacketId(String clientId) {
		return delegate.getPacketId(clientId);
	}

	@Override
	public void setClientReceiveMaximum(String clientId, int receiveMaximum) {
		delegate.setClientReceiveMaximum(clientId, receiveMaximum);
	}

	@Override
	public void setSessionExpiryInterval(String clientId, int sessionExpirySeconds, boolean cleanStart) {
		delegate.setSessionExpiryInterval(clientId, sessionExpirySeconds, cleanStart);
		persistSession(clientId);
	}

	@Override
	public void bindSession(String clientId, String connectionId, boolean cleanStart, boolean persistent, int sessionExpirySeconds) {
		// 接口默认实现会把 persistent 丢掉（退化成 setSessionExpiryInterval），
		// 这里必须显式转调，否则协议判定的持久会话在集群节点上会退化为非持久会话。
		delegate.bindSession(clientId, connectionId, cleanStart, persistent, sessionExpirySeconds);
		persistSession(clientId);
	}

	@Override
	public int getSessionExpiryInterval(String clientId) {
		return delegate.getSessionExpiryInterval(clientId);
	}

	@Override
	public boolean isCleanStart(String clientId) {
		return delegate.isCleanStart(clientId);
	}

	@Override
	public int getClientReceiveMaximum(String clientId) {
		return delegate.getClientReceiveMaximum(clientId);
	}

	@Override
	public int getPendingPublishCount(String clientId) {
		return delegate.getPendingPublishCount(clientId);
	}

	@Override
	public int getPendingPublishQuotaCount(String clientId) {
		return delegate.getPendingPublishQuotaCount(clientId);
	}

	@Override
	public void resetPendingPublishQuota(String clientId) {
		delegate.resetPendingPublishQuota(clientId);
	}

	/**
	 * 在途消息快照，转调本地会话管理器。
	 * <p>
	 * {@link IMqttSessionManager} 的默认实现返回空列表，本类若不重写，
	 * 集群模式下会话恢复拿不到任何在途记录，客户端重连后收不到续发的消息。
	 * </p>
	 *
	 * @param clientId 客户端 id
	 * @return 在途消息列表
	 */
	@Override
	public List<MqttPendingPublish> getPendingPublishes(String clientId) {
		return delegate.getPendingPublishes(clientId);
	}

	@Override
	public boolean tryAddPendingPublishBacklog(String clientId, PublishBacklogEntry entry) {
		return delegate.tryAddPendingPublishBacklog(clientId, entry);
	}

	/**
	 * 积压入队，转调本地会话管理器。
	 * <p>
	 * {@link IMqttSessionManager} 的默认实现是空操作，本类若不重写，
	 * 集群模式下窗口已满的 PUBLISH 不会进入积压队列，投递被静默丢弃。
	 * </p>
	 *
	 * @param clientId 客户端 id
	 * @param entry    待发送快照
	 */
	@Override
	public void addPendingPublishBacklog(String clientId, PublishBacklogEntry entry) {
		delegate.addPendingPublishBacklog(clientId, entry);
	}

	/**
	 * 积压出队，转调本地会话管理器（默认实现恒返回 null，会导致积压永不消费）。
	 *
	 * @param clientId 客户端 id
	 * @return 待发送快照
	 */
	@Override
	public PublishBacklogEntry pollPendingPublishBacklog(String clientId) {
		return delegate.pollPendingPublishBacklog(clientId);
	}

	/**
	 * 积压长度，转调本地会话管理器（默认实现恒返回 0，调用方无法观测积压）。
	 *
	 * @param clientId 客户端 id
	 * @return 积压大小
	 */
	@Override
	public int getPendingPublishBacklogSize(String clientId) {
		return delegate.getPendingPublishBacklogSize(clientId);
	}

	/**
	 * 标记 QoS2 在途消息已收到 PUBREC。
	 * <p>
	 * 走本类的 {@link #markPendingPublishPubRel}，保证在途存储的 QoS2 阶段同步更新。
	 *
	 * @param clientId  客户端 id
	 * @param messageId packetId
	 */
	@Override
	public void markPubRecReceived(String clientId, int messageId) {
		markPendingPublishPubRel(clientId, messageId);
	}

	/**
	 * 查询 QoS2 在途消息是否已收到 PUBREC，转调本地会话管理器。
	 *
	 * @param clientId  客户端 id
	 * @param messageId packetId
	 * @return 是否已收到 PUBREC
	 */
	@Override
	public boolean isPubRecReceived(String clientId, int messageId) {
		return delegate.isPubRecReceived(clientId, messageId);
	}

	/**
	 * 标记会话待过期，转调本地会话管理器。
	 *
	 * @param clientId 客户端 id
	 */
	@Override
	public void markSessionExpiry(String clientId) {
		delegate.markSessionExpiry(clientId);
	}

	/**
	 * 会话是否仍处于待过期状态，转调本地会话管理器。
	 *
	 * @param clientId 客户端 id
	 * @return 是否仍可被过期回收
	 */
	@Override
	public boolean isSessionPendingExpiry(String clientId) {
		return delegate.isSessionPendingExpiry(clientId);
	}

	/**
	 * 判断会话归属是否仍指向该连接，转调本地会话管理器。
	 *
	 * @param clientId     客户端 id
	 * @param connectionId 连接 id
	 * @return 是否仍是会话归属
	 */
	@Override
	public boolean isSessionOwner(String clientId, String connectionId) {
		return delegate.isSessionOwner(clientId, connectionId);
	}

	@Override
	public boolean hasSession(String clientId) {
		return delegate.hasSession(clientId) || isRemoteClient(clientId);
	}

	/**
	 * 离线消息入队，转调本地会话管理器。
	 * <p>
	 * {@link IMqttSessionManager} 的默认实现直接返回 {@code false}，本类若不重写，
	 * 集群模式下持久会话的离线消息会被静默丢弃（{@code SubscriptionForwardHandler}
	 * 拿到的入队结果永远是 false）。离线队列本身只属于持有该会话的节点，
	 * 因此转调本地实现即可；远程节点上的离线投递由消息转发到属主节点后处理。
	 * </p>
	 *
	 * @param clientId 客户端 id
	 * @param message  离线消息快照
	 * @return 是否入队成功
	 */
	@Override
	public boolean addOfflineMessage(String clientId, Message message) {
		return delegate.addOfflineMessage(clientId, message);
	}

	@Override
	public Message pollOfflineMessage(String clientId) {
		return delegate.pollOfflineMessage(clientId);
	}

	@Override
	public void pushOfflineMessageFirst(String clientId, Message message) {
		delegate.pushOfflineMessageFirst(clientId, message);
	}

	@Override
	public int getOfflineMessageCount(String clientId) {
		return delegate.getOfflineMessageCount(clientId);
	}

	@Override
	public boolean expire(String clientId, int sessionExpirySeconds) {
		return delegate.expire(clientId, sessionExpirySeconds);
	}

	@Override
	public boolean active(String clientId) {
		return delegate.active(clientId);
	}

	@Override
	public void remove(String clientId) {
		// 用 compute 原子地裁决归属，避免与并发的 registerRemoteClient 抢跑；
		// lambda 内只记录结论，真正的清理放到锁外执行（sessionStore.delete 可能落盘）。
		AtomicBoolean remoteOwned = new AtomicBoolean(false);
		clientNodeMap.compute(clientId, (id, owner) -> {
			// The old local socket can finish closing after a remote CONNECT took over.
			if (owner != null && !owner.equals(clusterManager.getLocalNodeId())) {
				remoteOwned.set(true);
				return owner;
			}
			return null;
		});
		if (remoteOwned.get()) {
			// 归属已移交远端：本地连接态失效，但订阅副本要留着——
			// V1 全量复制下，它正是本节点把消息转发给新 owner 的依据。
			delegate.removeSessionState(clientId);
			return;
		}
		// 会话整体删除时同步清理共享订阅的持久化成员（owner/backup/members），
		// 否则 H2 shared_sub: 记录里残留已断开客户端，故障恢复后被当幽灵成员复活
		Map<String, TrackedRoute> removed = routeSubscriptions.remove(clientId);
		if (removed != null && !removed.isEmpty()) {
			removeSharedMembership(removed, clientId);
		}
		delegate.remove(clientId);
		// V3 session persistence: clear the persistent record on disconnect.
		if (sessionStore != null) {
			sessionStore.delete(clientId);
		}
	}

	/**
	 * 只清除本地连接态，保留订阅副本。归属已移交远端时使用。
	 *
	 * @param clientId the client identifier
	 */
	@Override
	public void removeSessionState(String clientId) {
		delegate.removeSessionState(clientId);
	}

	@Override
	public void clean() {
		delegate.clean();
		clientNodeMap.clear();
		routeSubscriptions.clear();
	}
}
