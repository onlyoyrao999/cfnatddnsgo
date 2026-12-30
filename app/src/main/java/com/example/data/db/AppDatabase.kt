package com.example.data.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.model.CfDnsRuleEntity
import com.example.data.model.ScanHistoryEntity
import com.example.data.model.ScannedIpEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ScannedIpDao {
    @Query("SELECT * FROM saved_ips ORDER BY speedMbps DESC, latencyMs ASC")
    fun getAllSavedIps(): Flow<List<ScannedIpEntity>>

    @Query("SELECT * FROM saved_ips WHERE isFavorite = 1 ORDER BY speedMbps DESC, latencyMs ASC")
    fun getFavoriteIps(): Flow<List<ScannedIpEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertIp(ip: ScannedIpEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertIps(ips: List<ScannedIpEntity>)

    @Query("UPDATE saved_ips SET isFavorite = :isFav WHERE ip = :ip")
    suspend fun updateFavorite(ip: String, isFav: Boolean)

    @Delete
    suspend fun deleteIp(ip: ScannedIpEntity)

    @Query("DELETE FROM saved_ips WHERE ip = :ip")
    suspend fun deleteIpByAddress(ip: String)

    @Query("DELETE FROM saved_ips")
    suspend fun clearAll()

    @Query("DELETE FROM saved_ips WHERE ip NOT IN (SELECT ip FROM saved_ips ORDER BY testedAt DESC LIMIT 1000)")
    suspend fun trimToTop1000Newest()
}

@Dao
interface ScanHistoryDao {
    @Query("SELECT * FROM scan_history ORDER BY timestamp DESC LIMIT 50")
    fun getScanHistory(): Flow<List<ScanHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistory(history: ScanHistoryEntity)

    @Query("DELETE FROM scan_history")
    suspend fun clearHistory()
}

@Dao
interface CfDnsRuleDao {
    @Query("SELECT * FROM cf_dns_rules ORDER BY id DESC")
    fun getAllRules(): Flow<List<CfDnsRuleEntity>>

    @Query("SELECT * FROM cf_dns_rules WHERE isEnabled = 1")
    suspend fun getEnabledRules(): List<CfDnsRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRule(rule: CfDnsRuleEntity): Long

    @Update
    suspend fun updateRule(rule: CfDnsRuleEntity)

    @Query("DELETE FROM cf_dns_rules WHERE id = :id")
    suspend fun deleteRuleById(id: Long)

    @Query("UPDATE cf_dns_rules SET lastSyncStatus = :status, lastSyncedIp = :ip, lastSyncTime = :time WHERE id = :id")
    suspend fun updateSyncResult(id: Long, status: String, ip: String, time: Long)
}

@Database(
    entities = [ScannedIpEntity::class, ScanHistoryEntity::class, CfDnsRuleEntity::class],
    version = 4,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun scannedIpDao(): ScannedIpDao
    abstract fun scanHistoryDao(): ScanHistoryDao
    abstract fun cfDnsRuleDao(): CfDnsRuleDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        // v3 -> v4: saved_ips 增加 speedMbps 列（整表重建，保留数据）
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `saved_ips_new` (" +
                        "`ip` TEXT NOT NULL, `dataCenter` TEXT NOT NULL, `region` TEXT NOT NULL, " +
                        "`city` TEXT NOT NULL, `latencyMs` INTEGER NOT NULL, `testedAt` INTEGER NOT NULL, " +
                        "`ipVersion` TEXT NOT NULL, `isFavorite` INTEGER NOT NULL, `port` INTEGER NOT NULL, " +
                        "`speedMbps` REAL NOT NULL DEFAULT 0.0, PRIMARY KEY(`ip`))"
                )
                db.execSQL(
                    "INSERT OR REPLACE INTO `saved_ips_new` (ip, dataCenter, region, city, latencyMs, testedAt, ipVersion, isFavorite, port, speedMbps) " +
                        "SELECT ip, dataCenter, region, city, latencyMs, testedAt, ipVersion, isFavorite, port, 0.0 FROM `saved_ips`"
                )
                db.execSQL("DROP TABLE `saved_ips`")
                db.execSQL("ALTER TABLE `saved_ips_new` RENAME TO `saved_ips`")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                try {
                    db.execSQL("ALTER TABLE cf_dns_rules ADD COLUMN maxIpCount INTEGER NOT NULL DEFAULT 1")
                } catch (_: Exception) {
                    // Column might already exist
                }
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "cf_ip_scanner.db"
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
