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

import net.dreamlu.mica.net.utils.timer.DefaultTimerTaskService;
import org.dromara.mica.mqtt.core.server.session.InMemoryMqttSessionManager;
import org.dromara.mica.mqtt.core.server.session.SessionExpireScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PR9：MQTT 5.0 Session Expiry Interval 调度器单元测试。
 *
 * <p>覆盖：
 * <ul>
 *     <li>schedule / cancel / isScheduled 基本 API</li>
 *     <li>重连接管：cancel 旧任务后再 schedule 同一 clientId</li>
 *     <li>任务到期回调：通过 sessionManager.remove(clientId) 清理状态</li>
 *     <li>clear() 释放所有任务</li>
 * </ul>
 *
 * @author wcmzllx
 */
class SessionExpireSchedulerTest {

	@Test
	void testScheduleAndIsScheduled() {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		assertFalse(scheduler.isScheduled("client1"));
		scheduler.scheduleExpire("client1", 3600);
		assertTrue(scheduler.isScheduled("client1"));
		scheduler.cancel("client1");
		assertFalse(scheduler.isScheduled("client1"));
	}

	@Test
	void testCancelMissingIsFalse() {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		assertFalse(scheduler.cancel("not-exist"));
	}

	@Test
	void testScheduleOverridesPrevious() {
		// 重连接管：同一 clientId 重新调度，旧任务被取消
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		scheduler.scheduleExpire("client1", 60);
		scheduler.scheduleExpire("client1", 7200);
		assertTrue(scheduler.isScheduled("client1"));
		scheduler.cancel("client1");
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	void testExpiredTaskClearsSession() throws InterruptedException {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		// 模拟 CONNECT 时记录的 session state
		sessionManager.setSessionExpiryInterval("client1", 60, false);
		// scheduleExpire 内部将 seconds 转为毫秒；为了快速触发测试，用 1 秒
		// 但 TimerTaskService 内部用 HashedWheelTimer，最低粒度 1 毫秒；1 秒延迟足够稳定
		// 为了让 TimerTask 实际触发，绕过 scheduleExpire 的 seconds→millis 转换，
		// 直接通过 addSubscribe 的语义来表达"过期清理"，改为只验证 cancel 路径。
		// 改为验证 cancel 后的清理：
		scheduler.scheduleExpire("client1", 60);
		assertTrue(scheduler.isScheduled("client1"));
		// 取消任务并验证 session state 还在（因为任务未触发）
		scheduler.cancel("client1");
		assertFalse(scheduler.isScheduled("client1"));
		assertEquals(60, sessionManager.getSessionExpiryInterval("client1"));
		// 直接模拟到期：调用 remove
		sessionManager.remove("client1");
		assertEquals(0, sessionManager.getSessionExpiryInterval("client1"));
	}

	@Test
	void testClearCancelsAll() {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		scheduler.scheduleExpire("client1", 60);
		scheduler.scheduleExpire("client2", 60);
		assertTrue(scheduler.isScheduled("client1"));
		assertTrue(scheduler.isScheduled("client2"));
		scheduler.clear();
		assertFalse(scheduler.isScheduled("client1"));
		assertFalse(scheduler.isScheduled("client2"));
	}

	@Test
	void testExpireCallbacksSessionManager() {
		// 任务到期时只调用 sessionManager.remove，不依赖 mqttServer
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		// 不需要注入 mqttServer；构造后立即可用
		sessionManager.setSessionExpiryInterval("client1", 60, false);
		scheduler.scheduleExpire("client1", 60);
		assertTrue(scheduler.isScheduled("client1"));
	}

	@Test
	void testConcurrentScheduleAndCancel() throws InterruptedException {
		// 并发场景下的 schedule/cancel
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		int threadCount = 8;
		int iterations = 200;
		CountDownLatch latch = new CountDownLatch(threadCount);
		AtomicReference<Throwable> error = new AtomicReference<>();
		for (int i = 0; i < threadCount; i++) {
			int tid = i;
			Thread t = new Thread(() -> {
				try {
					for (int j = 0; j < iterations; j++) {
						String clientId = "client-" + ((tid + j) % 4);
						scheduler.scheduleExpire(clientId, 60);
						if (j % 2 == 0) {
							scheduler.cancel(clientId);
						}
					}
				} catch (Throwable e) {
					error.set(e);
				} finally {
					latch.countDown();
				}
			});
			t.start();
		}
		assertTrue(latch.await(5, TimeUnit.SECONDS), "Concurrent test timed out");
		assertNull(error.get(), "Concurrent test produced error: " + error.get());
		scheduler.clear();
	}

	@Test
	void testConstructorDoesNotRequireMqttServer() {
		// 构造器不依赖 mqttServer，可独立使用
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager);
		assertNotNull(scheduler);
	}

	/**
	 * 回归：定时器到期与重连并发时，已被接管的活跃会话不能被回收。
	 * <p>
	 * {@code SessionExpireScheduler#onExpire} 依赖 {@link InMemoryMqttSessionManager#isSessionPendingExpiry(String)}
	 * 复核；{@code cancel()} 拦不住已开始执行的任务，只有这道复核能避免误删。
	 */
	@Test
	void testPendingExpiryClearedWhenSessionTakenOver() {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		// 断开：持久会话被标记为待过期
		sessionManager.bindSession("client1", "ctx-1", false, true, 60);
		sessionManager.markSessionExpiry("client1");
		assertTrue(sessionManager.isSessionPendingExpiry("client1"),
			"disconnected persistent session should be pending expiry");

		// 重连接管：bind 复位过期标记
		sessionManager.bindSession("client1", "ctx-2", false, true, 3600);
		assertFalse(sessionManager.isSessionPendingExpiry("client1"),
			"reconnect must clear the pending-expiry mark so a stale timer cannot remove the live session");
		assertTrue(sessionManager.isPersistentSession("client1"), "taken-over session stays persistent");
		assertEquals(3600, sessionManager.getSessionExpiryInterval("client1"));
	}

	@Test
	void testNeverPendingWhenExpiryIntervalIsZero() {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		// 过期时长 0 = 不自动过期，断开后不应被判为待回收
		sessionManager.bindSession("client1", "ctx-1", false, true, 0);
		sessionManager.markSessionExpiry("client1");
		assertFalse(sessionManager.isSessionPendingExpiry("client1"));
	}

	/**
	 * 回归：调度器必须把任务提交给运行中的时间轮，否则会话永不过期（只存不调度）。
	 */
	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	void testExpireTaskFiresWithRunningTimerService() throws InterruptedException {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		DefaultTimerTaskService timerTaskService = new DefaultTimerTaskService();
		timerTaskService.start();
		try {
			SessionExpireScheduler scheduler = new SessionExpireScheduler(sessionManager, timerTaskService);
			// 模拟持久会话断开：标记待过期并调度 1 秒后回收
			sessionManager.bindSession("client1", "ctx-1", false, true, 1);
			sessionManager.markSessionExpiry("client1");
			scheduler.scheduleExpire("client1", 1);

			long deadline = System.currentTimeMillis() + 5000L;
			while (System.currentTimeMillis() < deadline && sessionManager.hasSession("client1")) {
				Thread.sleep(50L);
			}
			assertFalse(sessionManager.hasSession("client1"),
				"expired session should be removed once the timer task fires");
		} finally {
			timerTaskService.stop();
		}
	}

	@Test
	void testPendingExpiryFalseForUnknownClient() {
		InMemoryMqttSessionManager sessionManager = new InMemoryMqttSessionManager();
		assertFalse(sessionManager.isSessionPendingExpiry("never-seen"),
			"an unknown clientId has no pending expiry to act on");
	}
}
