package com.reader.app.data

import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** The device at the other end of a connection, as it described itself. Absent until it has said hello. */
@Entity(tableName = "peers")
data class PeerEntity(
  @PrimaryKey val channelId: String,
  val device: String? = null,
  val name: String? = null,
  val kind: String? = null,
  /** Capabilities, separated by spaces. */
  val can: String = "",
  val helloAt: Long = 0,
  /** When anything last came from it; millis on this phone's clock. */
  val heardAt: Long = 0,
  /** When this phone last introduced itself, and as which version. */
  val saidAt: Long = 0,
  val saidVersion: String? = null,
  /** Changes up to this one have been handed to the outgoing messages; 0 means none yet. */
  val sentSeq: Long = 0,
) {
  fun can(capability: String): Boolean = capability in can.split(' ')
  val app: Boolean get() = kind == "android"
}

/** A message to a connected device that waits until enough relays hold it. */
@Entity(tableName = "outgoing", indices = [Index("channelId")])
data class OutgoingEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val channelId: String, val topic: String, val payload: String,
  val createdAt: Long, val expiresAt: Long,
  val acceptedRelaysJson: String = "[]", val attempts: Int = 0, val nextAttemptAt: Long = 0,
)

/** An announced package of pictures. */
@Entity(tableName = "picture_packs", indices = [Index("documentId")])
data class PicturePackEntity(
  @PrimaryKey val packId: String, val channelId: String, val documentId: String, val message: String,
  val receivedAt: Long, val expiresAt: Long, val attempts: Int = 0, val nextAttemptAt: Long = 0,
)

/** One picture of an article. The file exists once [stored] is set. */
@Entity(tableName = "pictures", primaryKeys = ["documentId", "src"])
data class PictureEntity(
  val documentId: String, val src: String, val mime: String, val width: Int, val height: Int,
  val stored: Boolean, val addedAt: Long,
)

/** The last known change to one thing, whichever device made it. */
@Entity(tableName = "sync_state", primaryKeys = ["kind", "id"], indices = [Index("seq")])
data class SyncStateEntity(
  val kind: String, val id: String, val value: String,
  val at: Long, val by: String,
  /** Order in which this phone learned of the changes. */
  val seq: Long,
  /** The connection it came from; null for a change made here. */
  val source: String?,
  /** False while the library does not show it yet: the article is missing, or open right now. */
  val applied: Boolean,
)

/** An article this phone passes on to another one. */
@Entity(tableName = "sent_articles", primaryKeys = ["channelId", "documentId"])
data class SentArticleEntity(
  val channelId: String, val documentId: String,
  /** Part of the library from before the connection, which waits for a network without a data limit. */
  val library: Boolean,
  /** waiting, sent, received (it says so itself) or refused. */
  val state: String = "waiting",
  val transferId: String? = null, val sentAt: Long = 0, val expiresAt: Long = 0,
  /** When its pictures were handed over; 0 while they were not. */
  val picturesAt: Long = 0,
)

data class SyncedArticle(
  val documentId: String, val title: String, val sourceUrl: String?, val list: String,
  val progressBlockId: String?, val progressCharOffset: Int, val progressFraction: Float,
  val lastOpenedAt: Long, val capturedAt: Long, val createdAt: Long, val updatedAt: Long, val marks: Int,
)
data class SyncedLabel(val documentId: String, val name: String, val normalized: String, val createdAt: Long)

private const val DELETED_ARTICLES = "(SELECT id FROM sync_state WHERE kind = 'place' AND value = '\"deleted\"')"

@Dao
interface DeviceLinkDao {
  @Query("SELECT * FROM peers WHERE channelId = :channelId") suspend fun peer(channelId: String): PeerEntity?
  @Query("SELECT * FROM peers") suspend fun peers(): List<PeerEntity>
  @Query("SELECT * FROM peers") fun observePeers(): Flow<List<PeerEntity>>
  @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putPeer(peer: PeerEntity)

  @Insert suspend fun send(message: OutgoingEntity): Long
  @Query("SELECT * FROM outgoing WHERE id = :id") suspend fun outgoing(id: Long): OutgoingEntity?
  @Query("SELECT id FROM outgoing WHERE channelId = :channelId AND nextAttemptAt <= :now AND expiresAt > :now / 1000 ORDER BY id LIMIT :limit")
  suspend fun dueOutgoing(channelId: String, now: Long, limit: Int): List<Long>
  @Query("SELECT COUNT(*) FROM outgoing WHERE channelId = :channelId") suspend fun waitingOutgoing(channelId: String): Int
  @Update suspend fun updateOutgoing(message: OutgoingEntity)
  @Query("DELETE FROM outgoing WHERE id = :id") suspend fun dropOutgoing(id: Long)
  @Query("DELETE FROM outgoing WHERE channelId = :channelId AND topic = :topic") suspend fun dropOutgoing(channelId: String, topic: String)
  @Query("DELETE FROM outgoing WHERE expiresAt <= :nowSecs") suspend fun purgeOutgoing(nowSecs: Long)

  @Query("SELECT COUNT(*) FROM outgoing WHERE channelId = :channelId AND topic = :topic") suspend fun waitingOutgoing(channelId: String, topic: String): Int

  /** Messages nobody has refused yet. One that keeps failing must not hold up the others. */
  @Query("SELECT COUNT(*) FROM outgoing WHERE channelId = :channelId AND topic = :topic AND attempts < 2") suspend fun freshOutgoing(channelId: String, topic: String): Int
  @Query("DELETE FROM outgoing WHERE channelId = :channelId AND topic = 'article' AND payload LIKE '%\"transferId\":\"' || :transferId || '\"%'") suspend fun dropTransfer(channelId: String, transferId: String)

  /**
   * What was saved here after the connection was made and did not come through it. An article from
   * Chrome waits until [settledBefore]: the other phone may be getting it from there as well, and says so.
   */
  @Query("INSERT OR IGNORE INTO sent_articles (channelId, documentId, library, state, sentAt, expiresAt, picturesAt) SELECT :channelId, documentId, 0, 'waiting', 0, 0, 0 FROM documents WHERE createdAt > :since AND documentId NOT IN (SELECT documentId FROM transfer_outcomes WHERE channelId = :channelId AND status != 'rejected') AND documentId NOT IN " + DELETED_ARTICLES + " AND (createdAt <= :settledBefore OR documentId NOT IN (SELECT documentId FROM transfer_outcomes WHERE status = 'stored' AND channelId NOT IN (SELECT channelId FROM peers WHERE kind = 'android')))")
  suspend fun offerNew(channelId: String, since: Long, settledBefore: Long)
  /** All the rest, except what the other phone has told of itself, or deleted. */
  @Query("INSERT OR IGNORE INTO sent_articles (channelId, documentId, library, state, sentAt, expiresAt, picturesAt) SELECT :channelId, documentId, 1, 'waiting', 0, 0, 0 FROM documents WHERE documentId NOT IN (SELECT documentId FROM transfer_outcomes WHERE channelId = :channelId AND status != 'rejected') AND documentId NOT IN (SELECT id FROM sync_state WHERE kind = 'article' AND source = :channelId) AND documentId NOT IN " + DELETED_ARTICLES)
  suspend fun offerLibrary(channelId: String)
  /** The other phone says that it has the article. */
  @Query("INSERT OR IGNORE INTO sent_articles (channelId, documentId, library, state, sentAt, expiresAt, picturesAt) VALUES (:channelId, :documentId, 0, 'received', 0, 0, :now)")
  suspend fun addHeld(channelId: String, documentId: String, now: Long)
  @Query("UPDATE sent_articles SET state = 'received', picturesAt = :now WHERE channelId = :channelId AND documentId = :documentId AND state = 'waiting'")
  suspend fun markHeld(channelId: String, documentId: String, now: Long)
  /** Articles of the library under way without a receipt. */
  @Query("SELECT COUNT(*) FROM sent_articles WHERE channelId = :channelId AND library = 1 AND state = 'sent' AND sentAt > :since") suspend fun underWay(channelId: String, since: Long): Int
  @Query("SELECT COUNT(*) FROM sent_articles WHERE library = 1 AND state = 'waiting'") suspend fun waitingLibrary(): Int
  /** The relays have forgotten it, no receipt came, and the other phone has been there since. */
  @Query("UPDATE sent_articles SET state = 'waiting' WHERE channelId = :channelId AND state = 'sent' AND expiresAt <= :nowSecs AND sentAt < :heardAt")
  suspend fun offerAgain(channelId: String, nowSecs: Long, heardAt: Long)
  @Query("SELECT s.* FROM sent_articles s JOIN documents d ON d.documentId = s.documentId WHERE s.channelId = :channelId AND s.state = 'waiting' AND (s.library = 0 OR :library) AND s.documentId NOT IN " + DELETED_ARTICLES + " ORDER BY s.library, d.createdAt DESC LIMIT 1")
  suspend fun nextArticle(channelId: String, library: Boolean): SentArticleEntity?
  @Query("SELECT * FROM sent_articles WHERE channelId = :channelId AND documentId = :documentId") suspend fun sent(channelId: String, documentId: String): SentArticleEntity?
  @Query("SELECT * FROM sent_articles WHERE channelId = :channelId AND transferId = :transferId") suspend fun sentAs(channelId: String, transferId: String): SentArticleEntity?
  @Query("SELECT * FROM sent_articles s WHERE channelId = :channelId AND state IN ('sent', 'received') AND picturesAt = 0 AND EXISTS (SELECT 1 FROM pictures p WHERE p.documentId = s.documentId) AND NOT EXISTS (SELECT 1 FROM pictures p WHERE p.documentId = s.documentId AND (p.stored = 0 OR p.addedAt > :before)) LIMIT :limit")
  suspend fun picturesToSend(channelId: String, before: Long, limit: Int): List<SentArticleEntity>
  @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putSent(value: SentArticleEntity)
  @Query("SELECT COUNT(*) FROM sent_articles WHERE channelId = :channelId AND state = 'waiting' AND documentId IN (SELECT documentId FROM documents) AND documentId NOT IN " + DELETED_ARTICLES) fun observeWaitingArticles(channelId: String): Flow<Int>
  @Query("SELECT COUNT(*) FROM sent_articles WHERE channelId = :channelId AND state = 'refused' AND documentId IN (SELECT documentId FROM documents)") fun observeRefusedArticles(channelId: String): Flow<Int>
  @Query("DELETE FROM sent_articles WHERE channelId NOT IN (SELECT channelId FROM channels WHERE revokedAt IS NULL)") suspend fun forgetSent()
  @Query("SELECT EXISTS(SELECT 1 FROM channels c JOIN peers p ON p.channelId = c.channelId WHERE p.kind = 'android' AND c.trustedSenderPubkey = :sender AND c.receiverPubkey = :receiver)")
  suspend fun appOf(sender: String, receiver: String): Boolean
  /** The same phone connected once more: only the latest connection counts. */
  @Query("SELECT c.channelId FROM channels c JOIN peers p ON p.channelId = c.channelId WHERE c.revokedAt IS NULL AND c.state = 'active' AND p.kind = 'android' AND EXISTS (SELECT 1 FROM channels n JOIN peers q ON q.channelId = n.channelId WHERE n.revokedAt IS NULL AND n.state = 'active' AND q.kind = 'android' AND q.device = p.device AND n.createdAt > c.createdAt)")
  suspend fun superseded(): List<String>

  /** Everything known about one article, its labels and highlights included. */
  @Query("SELECT * FROM sync_state WHERE (kind IN ('article', 'place', 'progress') AND id = :id) OR (kind = 'label' AND id LIKE :id || '/%') OR (kind = 'highlight' AND id IN (SELECT id FROM highlights WHERE documentId = :id))")
  suspend fun statesOf(id: String): List<SyncStateEntity>
  @Query("SELECT t.documentId FROM transfer_outcomes t JOIN peers p ON p.channelId = t.channelId WHERE p.kind = 'android' AND t.status = 'stored'") suspend fun fromPhones(): List<String>
  /** An article from another phone is as old as it is there. */
  @Query("UPDATE documents SET createdAt = :at, capturedAt = MIN(capturedAt, :at) WHERE documentId = :id AND createdAt > :at AND documentId IN (SELECT t.documentId FROM transfer_outcomes t WHERE t.channelId = :source AND t.status = 'stored')")
  suspend fun backdate(id: String, at: Long, source: String)
  @Query("UPDATE documents SET createdAt = :at, capturedAt = MIN(capturedAt, :at) WHERE documentId = :id AND createdAt > :at") suspend fun backdate(id: String, at: Long)

  @Query("SELECT * FROM sync_state WHERE kind = :kind AND id = :id") suspend fun state(kind: String, id: String): SyncStateEntity?
  @Query("SELECT * FROM sync_state WHERE kind = :kind") suspend fun states(kind: String): List<SyncStateEntity>
  @Query("SELECT * FROM sync_state WHERE applied = 0") suspend fun unapplied(): List<SyncStateEntity>
  @Query("SELECT * FROM sync_state WHERE kind = 'progress' AND id = :id AND applied = 0") fun observeWaitingProgress(id: String): Flow<SyncStateEntity?>
  @Query("SELECT * FROM sync_state WHERE seq > :seq AND at >= :since AND (source IS NULL OR source != :channelId) ORDER BY seq LIMIT :limit")
  suspend fun changesAfter(seq: Long, since: Long, channelId: String, limit: Int): List<SyncStateEntity>
  @Query("SELECT COALESCE(MAX(seq), 0) FROM sync_state") suspend fun lastSeq(): Long
  @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putState(value: SyncStateEntity)
  @Query("DELETE FROM sync_state WHERE at < :before AND value = 'null'") suspend fun purgeRemovals(before: Long)

  @Query("SELECT documentId, title, sourceUrl, list, progressBlockId, progressCharOffset, progressFraction, lastOpenedAt, capturedAt, createdAt, updatedAt, (SELECT COUNT(*) FROM highlights h WHERE h.documentId = documents.documentId) AS marks FROM documents")
  suspend fun articles(): List<SyncedArticle>
  @Query("SELECT a.documentId AS documentId, l.name AS name, l.normalized AS normalized, a.createdAt AS createdAt FROM document_labels a JOIN labels l ON l.labelId = a.labelId")
  suspend fun labels(): List<SyncedLabel>
  @Query("UPDATE documents SET progressBlockId = :block, progressCharOffset = :offset, progressFraction = :fraction, state = 'reading', lastOpenedAt = MAX(lastOpenedAt, :at), updatedAt = :now WHERE documentId = :id")
  suspend fun moveReading(id: String, block: String, offset: Int, fraction: Float, at: Long, now: Long)
  /** Changes whenever anything that is told to other devices may have changed. */
  @Query("""SELECT (SELECT COUNT(*) || ':' || COALESCE(MAX(updatedAt), 0) || ':' || COALESCE(SUM(updatedAt % 1000003), 0) FROM documents) || '/' ||
    (SELECT COUNT(*) || ':' || COALESCE(MAX(updatedAt), 0) || ':' || COALESCE(SUM(updatedAt % 1000003), 0) FROM highlights) || '/' ||
    (SELECT COUNT(*) || ':' || COALESCE(MAX(rowid), 0) || ':' || COALESCE(SUM(createdAt % 1000003), 0) FROM document_labels) || '/' ||
    (SELECT COALESCE(MAX(updatedAt), 0) FROM labels) || '/' || (SELECT COALESCE(MAX(seq), 0) FROM sync_state)""")
  suspend fun revision(): String

  @Query("DELETE FROM peers WHERE channelId NOT IN (SELECT channelId FROM channels WHERE revokedAt IS NULL)") suspend fun forgetPeers()
  @Query("DELETE FROM outgoing WHERE channelId NOT IN (SELECT channelId FROM channels WHERE revokedAt IS NULL)") suspend fun forgetOutgoing()
}

@Dao
interface PictureDao {
  @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun addPack(pack: PicturePackEntity): Long
  @Query("SELECT * FROM picture_packs WHERE packId = :id") suspend fun pack(id: String): PicturePackEntity?
  @Query("SELECT * FROM picture_packs WHERE documentId = :id AND expiresAt > :nowSecs ORDER BY receivedAt") suspend fun packsOf(id: String, nowSecs: Long): List<PicturePackEntity>
  @Query("SELECT * FROM picture_packs WHERE nextAttemptAt <= :now AND expiresAt > :now / 1000 ORDER BY receivedAt DESC LIMIT 20") suspend fun duePacks(now: Long): List<PicturePackEntity>
  @Query("UPDATE picture_packs SET attempts = attempts + 1, nextAttemptAt = :next WHERE packId = :id") suspend fun tried(id: String, next: Long)
  @Query("DELETE FROM picture_packs WHERE packId = :id") suspend fun dropPack(id: String)
  @Query("DELETE FROM picture_packs WHERE expiresAt <= :nowSecs") suspend fun purgePacks(nowSecs: Long)
  @Query("DELETE FROM picture_packs WHERE documentId = :id") suspend fun dropPacksOf(id: String)

  @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun announce(pictures: List<PictureEntity>)
  @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(picture: PictureEntity)
  @Query("SELECT * FROM pictures WHERE documentId = :id") suspend fun of(id: String): List<PictureEntity>
  @Query("SELECT * FROM pictures WHERE documentId = :id") fun observe(id: String): Flow<List<PictureEntity>>
  @Query("DELETE FROM pictures WHERE documentId = :id") suspend fun drop(id: String)
  /** Announced pictures whose package can no longer come. */
  @Query("DELETE FROM pictures WHERE stored = 0 AND documentId NOT IN (SELECT documentId FROM picture_packs)") suspend fun dropUnfulfilled()
  @Query("SELECT DISTINCT documentId FROM pictures WHERE addedAt < :before AND documentId NOT IN (SELECT documentId FROM documents)") suspend fun orphans(before: Long): List<String>
}

internal fun createDeviceLinkTables(db: SupportSQLiteDatabase) {
  db.execSQL("CREATE TABLE IF NOT EXISTS sent_articles (channelId TEXT NOT NULL, documentId TEXT NOT NULL, library INTEGER NOT NULL, state TEXT NOT NULL, transferId TEXT, sentAt INTEGER NOT NULL, expiresAt INTEGER NOT NULL, picturesAt INTEGER NOT NULL, PRIMARY KEY(channelId, documentId))")
  db.execSQL("CREATE TABLE IF NOT EXISTS peers (channelId TEXT NOT NULL PRIMARY KEY, device TEXT, name TEXT, kind TEXT, can TEXT NOT NULL, helloAt INTEGER NOT NULL, heardAt INTEGER NOT NULL, saidAt INTEGER NOT NULL, saidVersion TEXT, sentSeq INTEGER NOT NULL)")
  db.execSQL("CREATE TABLE IF NOT EXISTS outgoing (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, channelId TEXT NOT NULL, topic TEXT NOT NULL, payload TEXT NOT NULL, createdAt INTEGER NOT NULL, expiresAt INTEGER NOT NULL, acceptedRelaysJson TEXT NOT NULL, attempts INTEGER NOT NULL, nextAttemptAt INTEGER NOT NULL)")
  db.execSQL("CREATE INDEX IF NOT EXISTS index_outgoing_channelId ON outgoing (channelId)")
  db.execSQL("CREATE TABLE IF NOT EXISTS picture_packs (packId TEXT NOT NULL PRIMARY KEY, channelId TEXT NOT NULL, documentId TEXT NOT NULL, message TEXT NOT NULL, receivedAt INTEGER NOT NULL, expiresAt INTEGER NOT NULL, attempts INTEGER NOT NULL, nextAttemptAt INTEGER NOT NULL)")
  db.execSQL("CREATE INDEX IF NOT EXISTS index_picture_packs_documentId ON picture_packs (documentId)")
  db.execSQL("CREATE TABLE IF NOT EXISTS pictures (documentId TEXT NOT NULL, src TEXT NOT NULL, mime TEXT NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL, stored INTEGER NOT NULL, addedAt INTEGER NOT NULL, PRIMARY KEY(documentId, src))")
  db.execSQL("CREATE TABLE IF NOT EXISTS sync_state (kind TEXT NOT NULL, id TEXT NOT NULL, value TEXT NOT NULL, at INTEGER NOT NULL, `by` TEXT NOT NULL, seq INTEGER NOT NULL, source TEXT, applied INTEGER NOT NULL, PRIMARY KEY(kind, id))")
  db.execSQL("CREATE INDEX IF NOT EXISTS index_sync_state_seq ON sync_state (seq)")
}
