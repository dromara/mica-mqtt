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

import org.dromara.mica.mqtt.broker.rule.action.Action;
import org.dromara.mica.mqtt.broker.rule.action.ActionFactory;
import org.dromara.mica.mqtt.broker.rule.action.ActionRef;
import org.dromara.mica.mqtt.broker.rule.action.RuleActionExecutor;
import org.dromara.mica.mqtt.broker.rule.loader.RuleLoader;
import org.dromara.mica.mqtt.broker.rule.store.InMemoryRuleStore;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 规则加载器时机与动作池饱和回归测试。
 *
 * @author L.cm
 */
class RuleManagerLoaderTest {

	/**
	 * 已 start 后再 addLoader 也必须 loadAll + setListener 各一次；
	 * 重复 add 同一实例不得重复安装。
	 */
	@Test
	void addLoaderAfterStartInstallsExactlyOnce() {
		RuleManager manager = newManager();
		manager.start();

		CountingLoader loader = new CountingLoader("late");
		manager.addLoader(loader);
		assertEquals(1, loader.loadCount.get(), "late loader must be loaded immediately after start");
		assertEquals(1, loader.listenerCount.get(), "late loader must register its listener exactly once");

		// 再次添加同一实例不得重复安装
		manager.addLoader(loader);
		assertEquals(1, loader.loadCount.get(), "duplicate add must not reload the loader");
		assertEquals(1, loader.listenerCount.get(), "duplicate add must not re-register the listener");

		// 重复 start 也不得重复安装
		manager.start();
		assertEquals(1, loader.loadCount.get(), "repeated start must not reload the loader");
		manager.stop();
	}

	/**
	 * 启动前 addLoader 仍按原契约工作，且重复 start 不重复监听。
	 */
	@Test
	void addLoaderBeforeStartInstallsOnce() {
		RuleManager manager = newManager();
		CountingLoader loader = new CountingLoader("early");
		manager.addLoader(loader);
		manager.start();

		assertEquals(1, loader.loadCount.get());
		assertEquals(1, loader.listenerCount.get());
		manager.start();
		assertEquals(1, loader.loadCount.get());
		assertEquals(1, loader.listenerCount.get());
		manager.stop();
	}

	/**
	 * 动作池饱和时显式拒绝（AbortPolicy），绝不在提交线程执行慢动作。
	 */
	@Test
	void saturatedActionExecutorRejectsInsteadOfRunningOnCaller() throws Exception {
		RuleActionExecutor executor = new RuleActionExecutor(1, 1, 1);
		CountDownLatch block = new CountDownLatch(1);
		AtomicInteger ranOnCaller = new AtomicInteger();
		final Thread caller = Thread.currentThread();
		Runnable blocking = () -> {
			try {
				block.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		};

		// 占满工作线程与队列（core=1, max=1, queue=1）
		executor.submit(blocking);
		executor.submit(blocking);

		// 第三项必须被拒绝，而不是在提交（本）线程执行
		assertThrows(RejectedExecutionException.class,
			() -> executor.submit(() -> {
				if (Thread.currentThread() == caller) {
					ranOnCaller.incrementAndGet();
				}
			}),
			"saturated executor must reject the third task");
		assertEquals(0, ranOnCaller.get(), "rejected task must not run on the caller thread");
		block.countDown();
		executor.close();
	}

	private static RuleManager newManager() {
		RuleManager manager = new RuleManager();
		manager.setRuleStore(new InMemoryRuleStore());
		manager.registerActionFactory(new CountingActionFactory());
		return manager;
	}

	private static final class CountingActionFactory implements ActionFactory {
		@Override
		public String getType() {
			return "log";
		}

		@Override
		public Action create(ActionRef ref) {
			return new Action() {
				@Override
				public String getName() {
					return "log";
				}

				@Override
				public void send(RuleContext ctx) {
					// no-op
				}
			};
		}
	}

	private static final class CountingLoader implements RuleLoader {
		private final String source;
		private final AtomicInteger loadCount = new AtomicInteger();
		private final AtomicInteger listenerCount = new AtomicInteger();

		CountingLoader(String source) {
			this.source = source;
		}

		@Override
		public String getSource() {
			return source;
		}

		@Override
		public List<Rule> loadAll() {
			loadCount.incrementAndGet();
			return Collections.emptyList();
		}

		@Override
		public void setListener(RuleChangeListener listener) {
			listenerCount.incrementAndGet();
		}
	}
}
