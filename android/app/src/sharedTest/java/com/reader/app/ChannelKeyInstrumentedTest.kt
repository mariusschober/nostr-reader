package com.reader.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reader.app.data.ChannelEntity
import com.reader.app.data.ReaderDb
import com.reader.app.security.ChannelKeyLostException
import com.reader.app.security.KeystoreWrap
import com.reader.app.sync.openActiveChannelKeyOrRevoke
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChannelKeyInstrumentedTest {
  private val context = ApplicationProvider.getApplicationContext<Context>()

  private fun attempt(open: () -> ByteArray?): Triple<ByteArray?, Boolean, Boolean> = runBlocking {
    val db = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).build()
    try {
      val channel = ChannelEntity("c", "a".repeat(64), "b".repeat(64), 1, null, "[]", state = "active")
      db.channels().upsert(channel)
      var deleted = false
      val keys = object : KeystoreWrap(context) {
        override fun openChannelKey(channelId: String) = open()
        override fun deleteChannelKey(channelId: String) { deleted = true }
      }
      val key = openActiveChannelKeyOrRevoke(db, keys, channel)
      Triple(key, db.channels().active().isNotEmpty(), deleted)
    } finally { db.close() }
  }

  @Test fun oneKeyStoreErrorKeepsThePairing() {
    for (error in listOf(java.security.KeyStoreException("busy"), java.security.ProviderException("keystore restarted"))) {
      assertEquals(Triple(null, true, false), attempt { throw error })
    }
    assertTrue(attempt { ByteArray(32) }.second)
  }

  @Test fun aKeyThatIsGoneForGoodEndsThePairing() {
    assertEquals(Triple(null, false, true), attempt { null })
    assertEquals(Triple(null, false, true), attempt { throw ChannelKeyLostException(javax.crypto.AEADBadTagException()) })
  }
}
