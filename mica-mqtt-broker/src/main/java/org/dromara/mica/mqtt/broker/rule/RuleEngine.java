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

package org.dromara.mica.mqtt.broker.rule;

import net.dreamlu.mica.net.core.ChannelContext;
import net.dreamlu.mica.net.core.Node;
import org.dromara.mica.mqtt.broker.rule.action.Action;
import org.dromara.mica.mqtt.broker.rule.action.ActionRef;
import org.dromara.mica.mqtt.broker.rule.action.ActionRegistry;
import org.dromara.mica.mqtt.broker.rule.action.RuleActionExecutor;
import org.dromara.mica.mqtt.broker.rule.codec.PayloadCodec;
import org.dromara.mica.mqtt.broker.rule.codec.PayloadCodecRegistry;
import org.dromara.mica.mqtt.broker.rule.matcher.MatcherRegistry;
import org.dromara.mica.mqtt.broker.rule.matcher.RuleMatcher;
import org.dromara.mica.mqtt.broker.rule.metrics.RuleMetrics;
import org.dromara.mica.mqtt.broker.rule.metrics.RuleMetricsRecorder;
import org.dromara.mica.mqtt.broker.rule.store.RuleEvent;
import org.dromara.mica.mqtt.codec.MqttQoS;
import org.dromara.mica.mqtt.codec.message.MqttPublishMessage;
import org.dromara.mica.mqtt.core.server.func.IMqttFunctionMessageListener;
import org.dromara.mica.mqtt.core.server.func.MqttFunctionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 规则引擎入口：监听 RuleManager 变更，把每条 rule 挂到 MqttFunctionManager。
 *
 * @author L.cm
 */
public class RuleEngine {

	private static final Logger logger = LoggerFactory.getLogger(RuleEngine.class);

	/**
	 * 解码后的 payload 在 {@code RuleContext.attributes} 中的键名。
	 */
	public static final String PAYLOAD_ATTR = RuleContext.PAYLOAD_ATTR;

	private final RuleManager ruleManager;
	private final MqttFunctionManager functionManager;
	private final RuleMetrics metrics;
	private final ActionRegistry actionRegistry;
	private final MatcherRegistry matcherRegistry;
	private final PayloadCodecRegistry codecRegistry;
	private final RuleActionExecutor actionExecutor;
	private final ConcurrentMap<String, RuleFunctionListener> listenerMap = new ConcurrentHashMap<>();
	
	/**
	 * 看门狗调度线程池：独立于 actionExecutor，避免规则任务饱和时超时保护失效。
	 * 单线程足够：看门狗任务只检查 Future 状态并取消，不执行重活。
	 */
	private final ScheduledExecutorService watchdogScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "rule-watchdog-scheduler");
		t.setDaemon(true);
		return t;
	});

	/**
	 * 构造。
	 *
	 * @param ruleManager     规则管理器
	 * @param functionManager 函数监听管理器（broker 内共享）
	 * @param metrics         指标（可空，使用默认）
	 */
	public RuleEngine(RuleManager ruleManager,
					  MqttFunctionManager functionManager,
					  RuleMetrics metrics) {
		this(ruleManager, functionManager, metrics, new RuleActionExecutor());
	}

	/**
	 * 构造。
	 *
	 * @param ruleManager     规则管理器
	 * @param functionManager 函数监听管理器（broker 内共享）
	 * @param metrics         指标（可空，使用默认）
	 * @param actionExecutor  action 执行线程池；由本引擎负责关闭
	 */
	public RuleEngine(RuleManager ruleManager,
					  MqttFunctionManager functionManager,
					  RuleMetrics metrics,
					  RuleActionExecutor actionExecutor) {
		this.ruleManager = ruleManager;
		this.functionManager = functionManager;
		this.metrics = metrics == null ? new RuleMetricsRecorder() : metrics;
		this.actionRegistry = ruleManager.getActionRegistry();
		this.matcherRegistry = ruleManager.getMatcherRegistry();
		this.codecRegistry = ruleManager.getCodecRegistry();
		this.actionExecutor = actionExecutor == null ? new RuleActionExecutor() : actionExecutor;
	}

	/**
	 * 启动：执行 RuleManager.start()，事件回调会自动把 rule 挂到 functionManager。
	 */
	public void start() {
		ruleManager.start();
	}

	/**
	 * 停止：摘掉所有挂载并释放 action 资源（MqttClient / HTTP 连接等）。
	 * <p>
	 * 由 broker 的关闭流程通过 {@code MqttServerCreator#addShutdownHook} 调用。
	 * </p>
	 */
	public void stop() {
		for (RuleFunctionListener fn : listenerMap.values()) {
			functionManager.unregister(fn.getRule().getTopicFilter(), fn);
		}
		listenerMap.clear();
		// 先关闭 action 线程池并等待在途任务收尾：此时 action 注册表还在，
		// 在途任务仍能安全访问动作；再由 RuleManager.stop() 释放动作资源
		// （actionRegistry.clear() 会停止 MqttAction 客户端等），避免在途任务
		// 撞上刚被关闭的客户端或告警执行器
		actionExecutor.close();
		// 关闭独立的看门狗调度线程池
		watchdogScheduler.shutdownNow();
		try {
			if (!watchdogScheduler.awaitTermination(2, TimeUnit.SECONDS)) {
				logger.warn("watchdogScheduler did not terminate within 2s");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			logger.warn("watchdogScheduler shutdown interrupted");
		}
		ruleManager.stop();
	}

	public RuleMetrics getMetrics() {
		return metrics;
	}

	public MqttFunctionManager getFunctionManager() {
		return functionManager;
	}

	public RuleManager getRuleManager() {
		return ruleManager;
	}

	/**
	 * @return action 执行线程池
	 */
	public RuleActionExecutor getActionExecutor() {
		return actionExecutor;
	}
	/**
	 * 由装配流程调用，注册到 RuleManager。
	 */
	public void attach() {
		ruleManager.addListener(this::onRuleEvent);
	}

	private void onRuleEvent(RuleEvent evt) {
		switch (evt.getType()) {
			case ADDED:
			case UPDATED: {
				Rule rule = evt.getRule();
				// 先物化新规则需要的 matcher/action，成功后才切换监听。
				// 若物化失败（如外部 store 更新了未注册动作），保留旧监听不动，
				// 避免规则从"命中一次"变成"命中零次"且无法自愈。
				RuleMatcher matcher;
				List<Action> actions;
				try {
					matcher = matcherRegistry.get(rule.getMatcherType(), rule.getMatcherProps());
					actions = materializeActions(rule);
				} catch (RuntimeException e) {
					logger.error("rule {} install failed, keeping previous listener", rule.getId(), e);
					return;
				}
				// 摘掉旧的挂载；旧的 action 在下面按引用并集统一回收
				RuleFunctionListener prev = listenerMap.remove(rule.getId());
				if (prev != null) {
					functionManager.unregister(prev.getRule().getTopicFilter(), prev);
				}
				RuleFunctionListener fn = new RuleFunctionListener(rule, matcher, actions, metrics);
				listenerMap.put(rule.getId(), fn);
				functionManager.register(rule.getTopicFilter(), fn);
				releaseUnusedActions();
				logger.debug("rule {} attached to {}", rule.getId(), rule.getTopicFilter());
				break;
			}
			case REMOVED: {
				RuleFunctionListener fn = listenerMap.remove(evt.getRuleId());
				if (fn != null) {
					functionManager.unregister(fn.getRule().getTopicFilter(), fn);
				}
				// 删除规则后回收其 action（MqttAction 持有 MqttClient，不回收会常驻）
				releaseUnusedActions();
				logger.debug("rule {} detached", evt.getRuleId());
				break;
			}
			default:
				break;
		}
	}

	private List<Action> materializeActions(Rule rule) {
		List<ActionRef> refs = rule.getActions();
		if (refs.isEmpty()) {
			return Collections.emptyList();
		}
		List<Action> actions = new ArrayList<>(refs.size());
		for (ActionRef ref : refs) {
			actions.add(actionRegistry.materialize(ref));
		}
		return actions;
	}

	/**
	 * 回收不再被任何存活规则引用的 action。
	 */
	private void releaseUnusedActions() {
		Set<ActionRef> retained = new LinkedHashSet<>();
		for (RuleFunctionListener fn : listenerMap.values()) {
			retained.addAll(fn.getRule().getActions());
		}
		actionRegistry.retainAll(retained);
	}

	/**
	 * 单条规则的 function 监听器。
	 * <p>
	 * IO 线程只做「构造上下文 + 提交任务」，解码、匹配、actions 全部在
	 * action 线程池内串行执行：既保证 actions 的声明顺序与 {@code stopOnError}
	 * 语义，又不会让慢后端（HTTP / MQTT）阻塞 t-io 的 IO 线程。
	 * </p>
	 */
	private final class RuleFunctionListener implements IMqttFunctionMessageListener {
		private final Rule rule;
		private final RuleMatcher matcher;
		private final List<Action> actions;
		private final RuleMetrics metrics;

		RuleFunctionListener(Rule rule, RuleMatcher matcher, List<Action> actions, RuleMetrics metrics) {
			this.rule = rule;
			this.matcher = matcher;
			this.actions = actions;
			this.metrics = metrics;
		}

		Rule getRule() {
			return rule;
		}

		@Override
		public void onMessage(ChannelContext context, String clientId, String topic,
							  MqttQoS qos, MqttPublishMessage message) {
			if (!rule.isEnabled()) {
				return;
			}
			Map<String, String> headers = extractHeaders(message);
			Node clientNode = context == null ? null : context.getClientNode();
			Node serverNode = context == null ? null : context.getServerNode();
			RuleChannelInfo channelInfo = new RuleChannelInfo(
				clientNode == null ? null : clientNode.getIp(),
				clientNode == null ? 0 : clientNode.getPort(),
				serverNode == null ? null : serverNode.toString()
			);
			RuleContext ctx = new RuleContext(
				context, channelInfo, clientId, topic, qos,
				message.getPayload(), message.fixedHeader().isRetain(), headers, rule
			);
			// 当前正在执行的 action 名：供超时看门狗记录失败指标
			AtomicReference<String> currentAction = new AtomicReference<>(null);
			// 取消标志：看门狗超时后置位，链内据此跳过剩余 action
			AtomicBoolean cancelled = new AtomicBoolean(false);
			AtomicReference<Future<?>> watchdogRef = new AtomicReference<>();
			Future<?> future;
			try {
				future = actionExecutor.submit(() -> {
					try {
						executeRule(ctx, currentAction, cancelled);
					} catch (Exception e) {
						// 防御：executeRule 理论上已吞掉所有异常；若 InterruptedException
						// 逃逸到这里，立即清除中断标志，避免污染下一个复用该 worker 的任务
						Thread.interrupted();
						logger.error("rule {} execution escaped", rule.getId(), e);
					} finally {
						// 任务完成即取消看门狗，避免已完成的执行在定时队列里无界堆积
						Future<?> watchdog = watchdogRef.get();
						if (watchdog != null) {
							watchdog.cancel(false);
						}
						// 清除中断标志：看门狗超时用 future.cancel(true) 中断本线程，
						// 若 action 把 InterruptedException 吞掉，标志会残留下来，
						// 导致下一个复用该 worker 的任务被误判为 cancelled 而整条跳过
						Thread.interrupted();
					}
				});
			} catch (java.util.concurrent.RejectedExecutionException e) {
				// 动作池饱和：显式拒绝，在 IO 线程上只记录失败，不执行动作。
				// 绝不退回提交线程执行，否则慢后端会堵住 IO 线程且超时看门狗来不及介入。
				metrics.recordFailure(rule.getId(), "-", 0L);
				logger.error("rule {} rejected: action pool saturated (core/max/queue full), message dropped",
					rule.getId());
				return;
			}
			scheduleTimeout(ctx, currentAction, cancelled, future, watchdogRef);
		}

		/**
		 * 执行一条规则：解码 → 匹配 → 顺序执行 actions。
		 * <p>
		 * 该方法运行在 action 线程池线程上。
		 * </p>
		 */
		private void executeRule(RuleContext ctx, AtomicReference<String> currentAction,
								 AtomicBoolean cancelled) {
			try {
				decodePayload(ctx);
				if (matcher != null && !matcher.matches(ctx)) {
					return;
				}
				runActions(ctx, currentAction, cancelled);
			} catch (Exception e) {
				logger.error("rule {} execution failed", rule.getId(), e);
			}
		}

		/**
		 * 按声明顺序执行 actions。
		 */
		private void runActions(RuleContext ctx, AtomicReference<String> currentAction,
								AtomicBoolean cancelled) {
			for (Action action : actions) {
				// 超时后剩余 action 不再执行（中断标志可能被 action 吞掉，故同时看取消标志）
				if (cancelled.get() || Thread.currentThread().isInterrupted()) {
					logger.warn("rule {} cancelled, remaining actions skipped", rule.getId());
					return;
				}
				currentAction.set(action.getName());
				long start = System.nanoTime();
				try {
					action.send(ctx);
					metrics.recordSuccess(rule.getId(), action.getName(), costMs(start));
				} catch (InterruptedException e) {
					// 规则被超时中断：失败已由看门狗记录
					logger.warn("rule {} action {} interrupted", rule.getId(), action.getName());
					return;
				} catch (Exception e) {
					metrics.recordFailure(rule.getId(), action.getName(), costMs(start));
					logger.error("rule {} action {} failed", rule.getId(), action.getName(), e);
					if (rule.isStopOnError()) {
						return;
					}
				}
			}
		}

		/**
		 * 按规则声明的 codec 解码 payload，结果缓存在上下文中供 matcher / action 复用。
		 * <p>
		 * 每条消息每条规则只解码一次；解码失败时保留原始字节，不影响后续 action。
		 * </p>
		 */
		private void decodePayload(RuleContext ctx) {
			String codecType = rule.getCodecType();
			if (codecType == null || codecType.isEmpty()) {
				return;
			}
			PayloadCodec codec = codecRegistry.get(codecType);
			if (codec == null) {
				logger.warn("rule {} references unknown codec: {}", rule.getId(), codecType);
				return;
			}
			byte[] payload = ctx.getPayload();
			if (payload == null || payload.length == 0) {
				return;
			}
			try {
				Object decoded = codec.decode(payload);
				if (decoded != null) {
					ctx.attr(PAYLOAD_ATTR, decoded);
				}
			} catch (Exception e) {
				logger.warn("rule {} codec {} decode failed", rule.getId(), codecType, e);
			}
		}
	}

	/**
	 * 规则超时看门狗：超时未完成则中断规则任务并记录一次失败。
	 *
	 * @param ctx           规则上下文
	 * @param currentAction 当前执行中的 action 名
	 * @param cancelled     取消标志，超时后置位
	 * @param future        规则任务
	 */
	private void scheduleTimeout(RuleContext ctx, AtomicReference<String> currentAction,
								 AtomicBoolean cancelled, Future<?> future, AtomicReference<Future<?>> watchdogRef) {
		long timeoutMs = ctx.getRule().getTimeoutMs();
		if (timeoutMs <= 0) {
			return;
		}
		String ruleId = ctx.getRule().getId();
		try {
			// 使用独立的看门狗调度线程池，避免 actionExecutor 饱和时超时保护失效
			ScheduledFuture<?> watchdog = watchdogScheduler.schedule(() -> {
				if (future.isDone()) {
					return;
				}
				cancelled.set(Boolean.TRUE);
				future.cancel(true);
				String actionName = currentAction.get();
				metrics.recordFailure(ruleId, actionName == null ? "-" : actionName, timeoutMs);
				logger.error("rule {} timeout after {}ms, action {} cancelled",
					ruleId, timeoutMs, actionName == null ? "-" : actionName);
			}, timeoutMs, TimeUnit.MILLISECONDS);
			watchdogRef.set(watchdog);
		} catch (java.util.concurrent.RejectedExecutionException e) {
			// 看门狗调度线程池饱和（极端情况）：降级为无超时执行，记录指标
			logger.warn("rule {} watchdog scheduling rejected, timeout protection disabled", ruleId);
			// 不抛异常，让规则任务继续执行（无超时保护）
		}
	}

	/**
	 * 提取 MQTT 5.0 User Property 作为 headers。
	 * <p>
	 * {@code MqttPublishMessage.getProperties()} 内部使用
	 * {@code MqttProperties.withEmptyDefaults(...)}，对 MQTT 3.x 报文返回空属性集合，
	 * 因此无需 try/catch 兜底。
	 * </p>
	 */
	private static Map<String, String> extractHeaders(MqttPublishMessage message) {
		Map<String, String> headers = message.getProperties().getUserPropertiesMap();
		return headers.isEmpty() ? Collections.emptyMap() : headers;
	}

	private static long costMs(long startNanos) {
		return Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
	}
}
