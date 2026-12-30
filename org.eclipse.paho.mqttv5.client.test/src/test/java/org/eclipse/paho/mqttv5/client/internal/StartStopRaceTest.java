/*******************************************************************************
 * Copyright (c) 2026 Data In Motion Consulting GmbH.
 *
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License v2.0
 * and Eclipse Distribution License v1.0 which accompany this distribution.
 *
 * The Eclipse Public License is available at
 *    https://www.eclipse.org/legal/epl-2.0
 * and the Eclipse Distribution License is available at
 *   https://www.eclipse.org/org/documents/edl-v10.php
 *
 * Contributors:
 *    Mark Hoffmann - initial API and implementation
 *******************************************************************************/
package org.eclipse.paho.mqttv5.client.internal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.SocketFactory;

import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttActionListener;
import org.eclipse.paho.mqttv5.client.MqttAsyncClient;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.client.test.utilities.FakeMqttBroker;
import org.eclipse.paho.mqttv5.client.test.utilities.TestTiming;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.eclipse.paho.mqttv5.common.packet.MqttPublish;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

/**
 * Stopping the sender, receiver and callback threads at any moment around their start: the connect
 * must not wait forever, and no thread may stay behind (issue #68).
 */
public class StartStopRaceTest {

	private static final String CLIENT_ID = "start-stop-race";
	private static final long TIMEOUT = 5000;

	/** Gives access to the client's comms. */
	private static final class TestClient extends MqttAsyncClient {
		TestClient(String serverURI, String clientId, ScheduledExecutorService executor) throws MqttException {
			super(serverURI, clientId, new MemoryPersistence(), null, executor);
		}

		ClientComms comms() {
			return comms;
		}
	}

	private interface Action {
		void run() throws Exception;
	}

	private TestClient client;
	private ClientComms comms;
	private CommsCallback callback;
	private ScheduledExecutorService executor;
	/** Holds the only thread of the executor until it is counted down. */
	private final CountDownLatch executorBusy = new CountDownLatch(1);

	@Before
	public void setUp() throws Exception {
		client = new TestClient("tcp://127.0.0.1:1", CLIENT_ID, null);
		comms = client.comms();
		callback = new CommsCallback(comms);
		callback.setClientState((ClientState) comms.getClientState());
		executor = Executors.newSingleThreadScheduledExecutor();
		executor.execute(new Runnable() {
			public void run() {
				awaitQuietly(executorBusy);
			}
		});
	}

	@After
	public void tearDown() throws Exception {
		executorBusy.countDown();
		callback.stop();
		executor.shutdownNow();
		client.close();
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await(TestTiming.scaled(4 * TIMEOUT), TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			// the v5 client interrupts tasks of an executor when it stops them
		}
	}

	/** Runs the action on its own thread and fails when it does not return. */
	private static void assertReturns(String what, final Action action) throws Exception {
		final CountDownLatch done = new CountDownLatch(1);
		final List<Exception> failures = new CopyOnWriteArrayList<Exception>();
		Thread thread = new Thread(new Runnable() {
			public void run() {
				try {
					action.run();
				} catch (Exception e) {
					failures.add(e);
				}
				done.countDown();
			}
		}, "test-action");
		thread.setDaemon(true);
		thread.start();
		Assert.assertTrue(what + " does not return", done.await(TestTiming.scaled(TIMEOUT), TimeUnit.MILLISECONDS));
		Assert.assertTrue(what + ": " + failures, failures.isEmpty());
	}

	/** Names and stacks of the live client threads with this suffix. */
	private static List<String> threads(String suffix) {
		List<String> threads = new ArrayList<String>();
		for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
			String name = entry.getKey().getName();
			if (name.startsWith("MQTT ") && name.endsWith(suffix)) {
				threads.add(name + " " + Arrays.toString(entry.getValue()));
			}
		}
		return threads;
	}

	private static void assertNoThreads(final String suffix) throws Exception {
		boolean gone = TestTiming.waitFor(new TestTiming.Condition() {
			public boolean met() {
				return threads(suffix).isEmpty();
			}
		}, TIMEOUT);
		Assert.assertTrue("threads left: " + threads(suffix), gone);
	}

	private CommsSender sender() {
		return new CommsSender(comms, (ClientState) comms.getClientState(), new CommsTokenStore(CLIENT_ID), new ByteArrayOutputStream());
	}

	private CommsReceiver receiver() {
		return new CommsReceiver(comms, (ClientState) comms.getClientState(), new CommsTokenStore(CLIENT_ID),
				new ByteArrayInputStream(new byte[0]));
	}

	private void assertExecutorFree() throws Exception {
		executorBusy.countDown();
		final CountDownLatch free = new CountDownLatch(1);
		executor.execute(new Runnable() {
			public void run() {
				free.countDown();
			}
		});
		Assert.assertTrue("a stopped task keeps the executor's thread",
				free.await(TestTiming.scaled(TIMEOUT), TimeUnit.MILLISECONDS));
	}

	@Test
	public void testSenderStoppedWhileQueued() throws Exception {
		final CommsSender sender = sender();
		assertReturns("start() and stop()", new Action() {
			public void run() {
				sender.start("MQTT Snd: queued", executor);
				sender.stop();
			}
		});
		Assert.assertFalse(sender.isRunning());
		assertExecutorFree();
	}

	@Test
	public void testReceiverStoppedWhileQueued() throws Exception {
		final CommsReceiver receiver = receiver();
		assertReturns("start() and stop()", new Action() {
			public void run() {
				receiver.start("MQTT Rec: queued", executor);
				receiver.stop();
			}
		});
		Assert.assertFalse(receiver.isRunning());
		assertExecutorFree();
	}

	@Test
	public void testCallbackStoppedWhileQueued() throws Exception {
		assertReturns("start() and stop()", new Action() {
			public void run() {
				callback.start("MQTT Call: queued", executor);
				callback.stop();
			}
		});
		Assert.assertFalse(callback.isRunning());
		assertExecutorFree();
	}

	/** The next connection starts the callback while the stopped task of the last one is still queued. */
	@Test
	public void testCallbackRestartedWhileQueued() throws Exception {
		assertReturns("start(), stop() and start()", new Action() {
			public void run() {
				callback.start("MQTT Call: queued", executor);
				callback.stop();
				callback.start("MQTT Call: queued", executor);
			}
		});
		final CountDownLatch arrived = new CountDownLatch(1);
		callback.setCallback(new TestCallback() {
			@Override
			public void messageArrived(String topic, MqttMessage message) {
				arrived.countDown();
			}
		});
		executorBusy.countDown();
		callback.messageArrived(message());
		Assert.assertTrue("no callback thread", arrived.await(TestTiming.scaled(TIMEOUT), TimeUnit.MILLISECONDS));
		callback.stop();
		assertExecutorFree();
	}

	@Test
	public void testStoppedRightAfterTheStart() throws Exception {
		final String suffix = ": right-after";
		assertReturns("start() and stop()", new Action() {
			public void run() {
				for (int i = 0; i < 200; i++) {
					CommsSender sender = sender();
					sender.start("MQTT Snd" + suffix, null);
					sender.stop();
					CommsReceiver receiver = receiver();
					receiver.start("MQTT Rec" + suffix, null);
					receiver.stop();
					callback.start("MQTT Call" + suffix, null);
					callback.stop();
				}
			}
		});
		assertNoThreads(suffix);
	}

	/** A connection is lost and opened again while the application is still in a callback. */
	@Test
	public void testCallbackRestartedWhileBusy() throws Exception {
		final CountDownLatch stopped = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final CountDownLatch second = new CountDownLatch(1);
		final List<Thread> threads = new CopyOnWriteArrayList<Thread>();
		callback.setCallback(new TestCallback() {
			@Override
			public void messageArrived(String topic, MqttMessage message) {
				threads.add(Thread.currentThread());
				if (threads.size() == 1) {
					callback.stop();
					stopped.countDown();
					awaitQuietly(release);
				} else {
					second.countDown();
				}
			}
		});
		callback.start("MQTT Call: busy", null);
		callback.messageArrived(message());
		Assert.assertTrue(stopped.await(TestTiming.scaled(TIMEOUT), TimeUnit.MILLISECONDS));

		assertReturns("start()", new Action() {
			public void run() {
				callback.start("MQTT Call: busy", null);
			}
		});
		callback.messageArrived(message());
		TestTiming.observe(200);
		Assert.assertEquals("callbacks run in parallel", 1, threads.size());
		release.countDown();
		Assert.assertTrue("no callback thread", second.await(TestTiming.scaled(TIMEOUT), TimeUnit.MILLISECONDS));
		Assert.assertSame(threads.get(0), threads.get(1));
		callback.stop();
		assertNoThreads(": busy");
	}

	/** The connection is shut down after the socket is open and before the threads are started. */
	@Test
	public void testShutdownBeforeTheThreadsStart() throws Exception {
		final String clientId = "shutdown-before-start";
		ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
		final TestClient connecting = new TestClient("tcp://127.0.0.1:" + server.getLocalPort(), clientId, null);
		try {
			final Socket socket = new Socket() {
				@Override
				public void connect(SocketAddress endpoint, int timeout) throws IOException {
					super.connect(endpoint, timeout);
					connecting.comms().shutdownConnection(null, new MqttException(0), null);
				}
			};
			MqttConnectionOptions options = new MqttConnectionOptions();
			options.setSocketFactory(new SocketFactory() {
				@Override
				public Socket createSocket() {
					return socket;
				}

				@Override
				public Socket createSocket(String host, int port) {
					throw new UnsupportedOperationException();
				}

				@Override
				public Socket createSocket(String host, int port, InetAddress localHost, int localPort) {
					throw new UnsupportedOperationException();
				}

				@Override
				public Socket createSocket(InetAddress host, int port) {
					throw new UnsupportedOperationException();
				}

				@Override
				public Socket createSocket(InetAddress host, int port, InetAddress localHost, int localPort) {
					throw new UnsupportedOperationException();
				}
			});
			assertConnectFailsOnce(connecting, options);
			assertNoThreads(": " + clientId);
			Assert.assertTrue("socket left open", socket.isClosed());
		} finally {
			connecting.close();
			server.close();
		}
	}

	@Test
	public void testDisconnectForciblyWhileConnecting() throws Exception {
		final String clientId = "forcibly-while-connecting";
		final FakeMqttBroker broker = new FakeMqttBroker();
		broker.setAnswering(false);
		TestClient connecting = new TestClient(broker.getServerURI(), clientId, null);
		try {
			ConnectListener listener = new ConnectListener();
			connecting.connect(new MqttConnectionOptions(), null, listener);
			Assert.assertTrue("no CONNECT", TestTiming.waitFor(new TestTiming.Condition() {
				public boolean met() {
					return broker.getConnectCount() == 1;
				}
			}, TIMEOUT));
			connecting.disconnectForcibly(0, 100, true);
			listener.assertFailedOnce();
			assertNoThreads(": " + clientId);
		} finally {
			connecting.close();
			broker.close();
		}
	}

	/** As in the issue: the connection is cut right after the connect, each time with a new client. */
	@Test
	public void testConnectionCutRightAfterTheConnect() throws Exception {
		final String clientId = "cut-after-connect";
		final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
		Thread acceptor = new Thread(new Runnable() {
			public void run() {
				while (!server.isClosed()) {
					try {
						server.accept().close();
					} catch (IOException e) {
						// server closed
					}
				}
			}
		}, "cutting-server");
		acceptor.setDaemon(true);
		acceptor.start();
		try {
			for (int i = 0; i < 100; i++) {
				TestClient cut = new TestClient("tcp://127.0.0.1:" + server.getLocalPort(), clientId, null);
				assertConnectFailsOnce(cut, new MqttConnectionOptions());
			}
		} finally {
			server.close();
		}
		assertNoThreads(": " + clientId);
	}

	/** Counts the calls for one connect; a success counts as 100, since every connect here must fail. */
	private static final class ConnectListener implements MqttActionListener {
		private final CountDownLatch called = new CountDownLatch(1);
		private final AtomicInteger calls = new AtomicInteger();

		public void onSuccess(IMqttToken token) {
			calls.addAndGet(100);
			called.countDown();
		}

		public void onFailure(IMqttToken token, Throwable exception) {
			calls.incrementAndGet();
			called.countDown();
		}

		void assertFailedOnce() throws Exception {
			Assert.assertTrue("connect token not completed", called.await(TestTiming.scaled(TIMEOUT), TimeUnit.MILLISECONDS));
			Assert.assertEquals("onFailure calls", 1, calls.get());
		}
	}

	private static void assertConnectFailsOnce(MqttAsyncClient client, MqttConnectionOptions options) throws Exception {
		ConnectListener listener = new ConnectListener();
		client.connect(options, null, listener);
		listener.assertFailedOnce();
	}

	private static MqttPublish message() {
		return new MqttPublish("topic", new MqttMessage(new byte[0], 0, false, new MqttProperties()), new MqttProperties());
	}

	private abstract static class TestCallback implements MqttCallback {
		public void disconnected(MqttDisconnectResponse disconnectResponse) {
		}

		public void mqttErrorOccurred(MqttException exception) {
		}

		public void deliveryComplete(IMqttToken token) {
		}

		public void connectComplete(boolean reconnect, String serverURI) {
		}

		public void authPacketArrived(int reasonCode, MqttProperties properties) {
		}
	}
}
