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

import org.dromara.mica.mqtt.broker.rule.codec.PayloadCodecFactory;
import org.dromara.mica.mqtt.broker.rule.codec.PayloadCodecRegistry;
import org.dromara.mica.mqtt.broker.rule.loader.RuleLoader;
import org.dromara.mica.mqtt.broker.rule.matcher.MatcherRegistry;
import org.dromara.mica.mqtt.broker.rule.matcher.RuleMatcher;
import org.dromara.mica.mqtt.broker.rule.matcher.RuleMatcherFactory;
import org.dromara.mica.mqtt.broker.rule.action.ActionFactory;
import org.dromara.mica.mqtt.broker.rule.action.ActionRef;
import org.dromara.mica.mqtt.broker.rule.action.ActionRegistry;
import org.dromara.mica.mqtt.broker.rule.store.RuleEvent;
import org.dromara.mica.mqtt.broker.rule.store.RuleStore;
import org.dromara.mica.mqtt.broker.rule.store.RuleStoreListener;
import org.dromara.mica.mqtt.core.util.TopicUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

/**
 * 规则增删改查 + 持久化 / 加载器编排。
 *
 * @author L.cm
 */
public class RuleManager {

	private static final Logger logger = LoggerFactory.getLogger(RuleManager.class);

	private final ActionRegistry actionRegistry = new ActionRegistry();
	private final MatcherRegistry matcherRegistry = new MatcherRegistry();
	private final PayloadCodecRegistry codecRegistry = new PayloadCodecRegistry();
	private final List<RuleLoader> loaders = new CopyOnWriteArrayList<>();
	private final List<RuleEventListener> listeners = new CopyOnWriteArrayList<>();
	private RuleStore ruleStore;
	private final AtomicBoolean started = new AtomicBoolean();
	/**
	 * 已经完成 loadAll + setListener 的加载器（按实例身份比较）。
	 * <p>
	 * {@code start()} 是幂等的，启动后再 {@code addLoader} 若只追加列表，
	 * 加载与监听次数都是 0。这里按加载器维度记录安装状态：
	 * 启动后新增的加载器立即安装一次，已安装的不会因重复 add 而重复监听。
	 * </p>
	 */
	// 加载器实例用默认 identity equals/hashCode，ConcurrentHashMap 即按实例身份比较，
	// 且 addLoader 与 start/stop 并发时不会损坏 IdentityHashMap
	private final Set<RuleLoader> installedLoaders =
		Collections.newSetFromMap(new ConcurrentHashMap<>());

	/**
	 * 标记「本次写入由本管理器发起」，避免 store 监听器重复派发事件。
	 */
	private final ThreadLocal<Boolean> internalWrite = ThreadLocal.withInitial(() -> Boolean.FALSE);

	/**
	 * 注册 action 工厂。
	 *
	 * @param factory 工厂
	 */
	public void registerActionFactory(ActionFactory factory) {
		actionRegistry.registerFactory(factory);
	}

	/**
	 * 注册 matcher 工厂。
	 *
	 * @param factory 工厂
	 */
	public void registerMatcherFactory(RuleMatcherFactory factory) {
		matcherRegistry.registerFactory(factory);
	}

	/**
	 * 注册具名 matcher 实例，多条规则可通过 {@code matcherType} 共享同一条件。
	 *
	 * @param name    名称
	 * @param matcher matcher 实例
	 */
	public void registerMatcher(String name, RuleMatcher matcher) {
		matcherRegistry.registerMatcher(name, matcher);
	}

	/**
	 * 注册 codec 工厂。
	 *
	 * @param factory 工厂
	 */
	public void registerCodecFactory(PayloadCodecFactory factory) {
		codecRegistry.registerFactory(factory);
	}

	public ActionRegistry getActionRegistry() {
		return actionRegistry;
	}

	public MatcherRegistry getMatcherRegistry() {
		return matcherRegistry;
	}

	public PayloadCodecRegistry getCodecRegistry() {
		return codecRegistry;
	}

	/**
	 * 设置持久化存储。
	 *
	 * @param store 存储
	 */
	public void setRuleStore(RuleStore store) {
		this.ruleStore = store;
	}

	/**
	 * 添加加载器。
	 *
	 * @param loader 加载器
	 */
	public void addLoader(RuleLoader loader) {
		if (loader == null || this.loaders.contains(loader)) {
			return;
		}
		this.loaders.add(loader);
		if (started.get()) {
			// 已启动：立即安装这个新加载器，避免 start 幂等开关把它挡在门外。
			installLoader(loader);
		}
	}

	/**
	 * 注册规则变更监听器。
	 *
	 * @param listener 监听器
	 */
	public void addListener(RuleEventListener listener) {
		this.listeners.add(listener);
	}

	/**
	 * 新增规则。
	 *
	 * @param rule 规则
	 * @return 保存后的规则
	 */
	public Rule addRule(Rule rule) {
		if (ruleStore == null) {
			throw new IllegalStateException("RuleStore is not set");
		}
		// 与 updateRule 同样的挂载校验：坏规则不能被静默持久化成"永不生效"
		validateRuleInstallable(rule);
		saveToStore(rule);
		fireEvent(RuleEvent.added(rule));
		return rule;
	}

	/**
	 * 更新规则（按 id）。
	 *
	 * @param id      规则 id
	 * @param updater 转换函数
	 * @return 更新后的规则
	 */
	public Rule updateRule(String id, UnaryOperator<Rule> updater) {
		if (ruleStore == null) {
			throw new IllegalStateException("RuleStore is not set");
		}
		Rule prev = ruleStore.find(id);
		if (prev == null) {
			throw new IllegalArgumentException("Rule not found: " + id);
		}
		Rule next = updater.apply(prev);
		if (next == null) {
			throw new IllegalArgumentException("Updater returned null for rule " + id);
		}
		if (!prev.getId().equals(next.getId())) {
			// 引擎按 id 维护监听，改 id 会留下旧 id 的孤儿监听并使新规则被执行两次
			throw new IllegalArgumentException("Rule id is immutable: " + prev.getId() + " -> " + next.getId());
		}
		// 先按新配置物化 matcher 与 action：安装失败时直接抛出，
		// 不写存储、不派发 UPDATED 事件，旧规则与旧监听保持不变（失败回滚）。
		validateRuleInstallable(next);
		saveToStore(next);
		fireEvent(RuleEvent.updated(next, prev.getId()));
		return next;
	}

	/**
	 * 校验规则能否挂载：按新配置解析 matcher 与全部 action。
	 * <p>
	 * 未注册的 action 类型或缺失的必填参数会在此抛出，调用方据此在写入前终止更新，
	 * 避免"存储已改成新版本、监听仍指向旧版本或干脆被摘掉"的不一致状态。
	 * </p>
	 *
	 * @param rule 待挂载规则
	 */
	private void validateRuleInstallable(Rule rule) {
		if (rule.getMatcherType() != null && !rule.getMatcherType().isEmpty()) {
			if (matcherRegistry.get(rule.getMatcherType(), rule.getMatcherProps()) == null) {
				throw new IllegalStateException("No RuleMatcher for type: " + rule.getMatcherType());
			}
		}
		for (ActionRef ref : rule.getActions()) {
			// materialize 会对未注册的 type / 工厂创建失败抛异常
			actionRegistry.materialize(ref);
		}
	}

	/**
	 * 删除规则。
	 *
	 * @param id 规则 id
	 * @return 是否删除成功
	 */
	public boolean removeRule(String id) {
		if (ruleStore == null) {
			throw new IllegalStateException("RuleStore is not set");
		}
		if (ruleStore.find(id) == null) {
			return false;
		}
		deleteFromStore(id);
		fireEvent(RuleEvent.removed(id));
		return true;
	}

	/**
	 * 写入存储（标记为内部写入，store 监听器不再重复派发）。
	 */
	private void saveToStore(Rule rule) {
		internalWrite.set(Boolean.TRUE);
		try {
			ruleStore.save(rule);
		} finally {
			internalWrite.set(Boolean.FALSE);
		}
	}

	/**
	 * 从存储删除（标记为内部写入）。
	 */
	private void deleteFromStore(String id) {
		internalWrite.set(Boolean.TRUE);
		try {
			ruleStore.delete(id);
		} finally {
			internalWrite.set(Boolean.FALSE);
		}
	}

	public Rule getRule(String id) {
		return ruleStore == null ? null : ruleStore.find(id);
	}

	public List<Rule> listRules() {
		return ruleStore == null ? new ArrayList<>() : ruleStore.loadAll();
	}

	/**
	 * 按 topic 匹配规则（调试用）。
	 * <p>
	 * 只做 topic 层面的通配匹配，不涉及 matcher 条件与 enabled 开关。
	 * </p>
	 *
	 * @param topic 完整 topic
	 * @return 命中的规则列表
	 */
	public List<Rule> match(String topic) {
		List<Rule> matched = new ArrayList<>();
		if (topic == null) {
			return matched;
		}
		for (Rule rule : listRules()) {
			if (TopicUtil.match(rule.getTopicFilter(), topic)) {
				matched.add(rule);
			}
		}
		return matched;
	}

	/**
	 * 启动：执行加载器加载 + 监听 hot-reload。
	 * <p>
	 * 使用 {@link AtomicBoolean#compareAndSet(boolean, boolean)} 保证并发调用下只会
	 * 加载/派发一次事件（早期的 check-then-set 非原子，并发 start 会重复 fire ADDED）。
	 * </p>
	 */
	public void start() {
		if (!started.compareAndSet(false, true)) {
			return;
		}
		// 加载已有规则
		if (ruleStore != null) {
			for (Rule r : ruleStore.loadAll()) {
				fireEvent(RuleEvent.added(r));
			}
			// 存储侧热加载：外部（配置中心 / 其它节点）改动存储后，本地同步挂载
			ruleStore.setListener(new RuleStoreListener() {
				@Override
				public void onSaved(Rule rule) {
					if (Boolean.TRUE.equals(internalWrite.get())) {
						// 本管理器自身发起的写入，已由调用点派发事件
						return;
					}
					fireEvent(RuleEvent.added(rule));
				}

				@Override
				public void onDeleted(String ruleId) {
					if (Boolean.TRUE.equals(internalWrite.get())) {
						return;
					}
					fireEvent(RuleEvent.removed(ruleId));
				}
			});
		}
		// 执行 loader（按实例去重，重复 add 不会重复加载/监听）
		for (RuleLoader loader : loaders) {
			installLoader(loader);
		}
	}

	/**
	 * 安装单个加载器：loadAll + 注册热加载监听，整个过程每实例只执行一次。
	 *
	 * @param loader 加载器
	 */
	private void installLoader(RuleLoader loader) {
		if (loader == null || !installedLoaders.add(loader)) {
			return;
	}
		try {
			List<Rule> rules = loader.loadAll();
			for (Rule r : rules) {
				if (ruleStore != null) {
					saveToStore(r);
				}
				fireEvent(RuleEvent.added(r));
			}
			loader.setListener(new RuleChangeListener() {
				@Override
				public void onSaved(Rule rule) {
					if (ruleStore != null) {
						saveToStore(rule);
					}
					fireEvent(RuleEvent.added(rule));
				}

				@Override
				public void onDeleted(String ruleId) {
					if (ruleStore != null) {
						deleteFromStore(ruleId);
					}
					fireEvent(RuleEvent.removed(ruleId));
				}
			});
		} catch (Exception e) {
			// 加载失败时回滚标记，允许后续重试（例如文件暂时不可读）
			installedLoaders.remove(loader);
			logger.error("Failed to load rules from {}", loader.getSource(), e);
		}
	}

	/**
	 * 停止：清空所有缓存与注册的监听器、加载器。
	 */
	public void stop() {
		if (!started.compareAndSet(true, false)) {
			return;
		}
		// 先摘除 listeners，避免 stop 过程中事件回调造成状态不一致
		listeners.clear();
		// 关闭各 registry 缓存的资源（actionRegistry 会关闭 MqttAction 持有的 MqttClient）
		actionRegistry.clear();
		matcherRegistry.clear();
		codecRegistry.clear();
		// 停止加载器的热加载轮询，否则文件监听线程会一直活着
		for (RuleLoader loader : loaders) {
			try {
				loader.stop();
			} catch (Exception e) {
				logger.warn("Failed to stop rule loader: {}", loader.getSource(), e);
			}
		}
		// 清空加载器引用与安装状态，重启后可以重新加载
		loaders.clear();
		installedLoaders.clear();
	}

	private void fireEvent(RuleEvent event) {
		for (RuleEventListener l : listeners) {
			try {
				l.onRuleEvent(event);
			} catch (Exception e) {
				// 日志带上规则 id，否则出问题只能靠猜是哪条规则
				logger.warn("RuleEventListener failed on rule:{}, event:{}, error:{}",
					event == null ? null : event.getRuleId(),
					event == null ? null : event.getType(),
					e.getMessage(), e);
			}
		}
	}
}
