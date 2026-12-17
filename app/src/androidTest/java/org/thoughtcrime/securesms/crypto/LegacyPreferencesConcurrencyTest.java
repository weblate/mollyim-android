package org.thoughtcrime.securesms.crypto;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.thoughtcrime.securesms.util.SecurePreferenceManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.assertSame;

@RunWith(AndroidJUnit4.class)
public class LegacyPreferencesConcurrencyTest {
  @Test
  public void concurrentCallsReturnOneWrapper() throws Exception {
    Context context = ApplicationProvider.getApplicationContext();
    ExecutorService executor = Executors.newFixedThreadPool(8);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<SharedPreferences>> results = new ArrayList<>();
      for (int i = 0; i < 32; i++) {
        results.add(executor.submit(() -> {
          start.await();
          return SecurePreferenceManager.getSecurePreferences(context);
        }));
      }
      start.countDown();
      SharedPreferences first = results.get(0).get();
      for (Future<SharedPreferences> result : results) assertSame(first, result.get());
    } finally {
      executor.shutdownNow();
    }
  }
}
