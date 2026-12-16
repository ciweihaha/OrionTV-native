package com.oriontv.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.oriontv.core.storage.StorageKeys
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

// C4-P2-6：偏好文件损坏时用空偏好重建（默认值兜底），不再抛 CorruptionException
// 导致 onStart 的 .first() 崩溃、启动即崩溃循环。
private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = StorageKeys.SETTINGS,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * 设置类存储（DataStore Preferences）。
 * 注意：键名与 plan §5.4 的 AsyncStorage 键表保持一致；
 * RN 旧数据的首启迁移（读 RKStorage 库）见 RnMigration（D-P1-6），
 * 这里只提供新存储的读写 + 迁移完成标记。
 */
@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        /** 内置默认直播源：https://live.ciweihaha.dpdns.org/live.m3u（与 mytv / OrionTV-android 同源）。 */
        const val DEFAULT_M3U_URL = "https://live.ciweihaha.dpdns.org/live.m3u"
        /**
         * 第 75 轮：内置默认服务器地址（MoonTV，https://movie.ciweihaha.dpdns.org）——
         * 与 DEFAULT_M3U_URL 同款：键从未写过时返回默认值，新装即带登录服务器；
         * 用户改过地址后用用户的值；用户主动清空成空串时返回空串（键已存在，
         * ?: 不触发）。已装过、地址已是空串的机器，由 AuthRepository 的内置
         * 账号种入补上（见 ensureBuiltinAccount），这里只管新装。
         */
        const val DEFAULT_API_BASE_URL = "https://movie.ciweihaha.dpdns.org"

        /**
         * 第 95 轮域名迁移：已存设置里若是旧域名 ciweihaha.win 的地址
         * （2026-12-14 已过期），读出时改写到新域名 ciweihaha.dpdns.org，
         * 子域名与路径不变；用户自己的其他地址原样返回。
         *
         * 只改主机名部分（与 mytv / OrionTV-build 同款）：原先整串 replace
         * 会把路径/参数里出现的 ".ciweihaha.win" 也改掉，还会把
         * ciweihaha.win.evil.com 这类仿冒主机改成看着像自家的
         * ciweihaha.dpdns.org.evil.com。收藏/上次频道存的是含多个地址的
         * JSON，所以逐个 URL 的 authority 主机名匹配、全部改写；
         * userinfo 与端口原样保留。
         */
        private val URL_HOST = Regex("""(?i)(://(?:[^/@\s"']*@)?)([a-z0-9.-]+)""")

        fun migrateLegacyDomain(url: String): String =
            URL_HOST.replace(url) { match ->
                val host = match.groupValues[2].lowercase()
                val newHost = when {
                    host == "ciweihaha.win" -> "ciweihaha.dpdns.org"
                    host.endsWith(".ciweihaha.win") ->
                        host.removeSuffix(".ciweihaha.win") + ".ciweihaha.dpdns.org"
                    else -> match.groupValues[2]
                }
                match.groupValues[1] + newHost
            }
    }
    private object Keys {
        val API_BASE_URL = stringPreferencesKey("apiBaseUrl")
        val M3U_URL = stringPreferencesKey("m3uUrl")
        val REMOTE_INPUT_ENABLED = booleanPreferencesKey("remoteInputEnabled")
        val AUTO_SKIP_INTRO = booleanPreferencesKey("autoSkipIntro")
        val INTRO_SKIP_SECONDS = intPreferencesKey("introSkipSeconds")
        val NEXT_EPISODE_OVERLAY_ENABLED = booleanPreferencesKey("nextEpisodeOverlayEnabled")
        val INCOGNITO_MODE = booleanPreferencesKey("incognitoMode")
        /** 倍速记忆：关掉后开播一律 1×，也不保存新倍速（阶段 4）。 */
        val SPEED_MEMORY = booleanPreferencesKey("speedMemory")
        val UPDATE_LAST_CHECK_TIME = longPreferencesKey(StorageKeys.UPDATE_LAST_CHECK_TIME)
        val UPDATE_SKIP_VERSION = stringPreferencesKey(StorageKeys.UPDATE_SKIP_VERSION)
        /** 仅登录标记位，"1" 或 ""，不是 token（plan §5.4）。 */
        val AUTH_COOKIES = stringPreferencesKey(StorageKeys.AUTH_COOKIES)
        /** server-config 的 StorageType 缓存："localstorage" | "redis"。 */
        val STORAGE_TYPE = stringPreferencesKey("storageType")
        /**
         * B6-P1-2：server-config 是否成功拉取过（独立标记）——服务端不返回
         * StorageType 时 StorageType 仍是 ""，旧实现拿 "" 当“未知”，每次
         * 数据访问都重拉；拉取成功即置 true（无论 StorageType 是否返回）。
         */
        val SERVER_CONFIG_FETCHED = booleanPreferencesKey("serverConfigFetched")
        /** 上次直播频道 JSON（plan §5.4：mytv_live_last_channel，{url, name}）。 */
        val LIVE_LAST_CHANNEL = stringPreferencesKey(StorageKeys.LIVE_LAST_CHANNEL)

        /** 收藏直播频道 JSON（plan §5.4：mytv_live_fav_channels，List<LiveFavChannel>）。 */
        val LIVE_FAV_CHANNELS = stringPreferencesKey(StorageKeys.LIVE_FAV_CHANNELS)

        /** RN 首启迁移已跑过（D-P1-6）：跑完置 true，失败不置位、下次启动重试。 */
        val RN_MIGRATION_DONE = booleanPreferencesKey("rnMigrationDone")

        /** 第 76 轮 v2.0.15：Assrt 在线搜字幕的令牌（用户去 assrt.net 免费申请，填进字幕菜单）。 */
        val ASSRT_TOKEN = stringPreferencesKey("assrtToken")
    }

    val apiBaseUrl: Flow<String> = context.settingsDataStore.data.map { migrateLegacyDomain(it[Keys.API_BASE_URL] ?: DEFAULT_API_BASE_URL) }
    /**
     * 直播源地址：键从未写过时返回内置默认源（DEFAULT_M3U_URL），新装即能看直播；
     * 用户在设置里改过地址后用用户的值；用户主动清空成空串时返回空串——键已存在，
     * ?: 不触发，直播回到“未配”空态，不会自动恢复默认值。
     */
    val m3uUrl: Flow<String> = context.settingsDataStore.data.map { migrateLegacyDomain(it[Keys.M3U_URL] ?: DEFAULT_M3U_URL) }
    val remoteInputEnabled: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.REMOTE_INPUT_ENABLED] ?: false }
    val autoSkipIntro: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.AUTO_SKIP_INTRO] ?: true }
    val introSkipSeconds: Flow<Int> = context.settingsDataStore.data.map { it[Keys.INTRO_SKIP_SECONDS] ?: 90 }
    val nextEpisodeOverlayEnabled: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.NEXT_EPISODE_OVERLAY_ENABLED] ?: true }
    val incognitoMode: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.INCOGNITO_MODE] ?: false }
    val speedMemory: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.SPEED_MEMORY] ?: true }
    val updateLastCheckTime: Flow<Long> = context.settingsDataStore.data.map { it[Keys.UPDATE_LAST_CHECK_TIME] ?: 0L }
    val updateSkipVersion: Flow<String> = context.settingsDataStore.data.map { it[Keys.UPDATE_SKIP_VERSION].orEmpty() }
    val authCookies: Flow<String> = context.settingsDataStore.data.map { it[Keys.AUTH_COOKIES].orEmpty() }
    val storageType: Flow<String> = context.settingsDataStore.data.map { it[Keys.STORAGE_TYPE].orEmpty() }
    val serverConfigFetched: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.SERVER_CONFIG_FETCHED] ?: false }
    // 第 95 轮：上次频道/收藏频道 JSON 里存的是频道播放地址，迁移前存的
    // 是旧域名 live.ciweihaha.win（55 台里 54 台走自家域名），读出时同样
    // 改写新域名，否则收藏与续播点开全是死链。
    val liveLastChannel: Flow<String> = context.settingsDataStore.data.map { migrateLegacyDomain(it[Keys.LIVE_LAST_CHANNEL].orEmpty()) }
    val liveFavChannels: Flow<String> = context.settingsDataStore.data.map { migrateLegacyDomain(it[Keys.LIVE_FAV_CHANNELS].orEmpty()) }
    val rnMigrationDone: Flow<Boolean> = context.settingsDataStore.data.map { it[Keys.RN_MIGRATION_DONE] ?: false }
    /** 第 76 轮 v2.0.15：Assrt 令牌（空串 = 未填，在线搜字幕时提示去申请）。 */
    val assrtToken: Flow<String> = context.settingsDataStore.data.map { it[Keys.ASSRT_TOKEN].orEmpty() }

    /**
     * B13-P2-4：一次快照同时取 StorageType 与服务器地址——调用方（见
     * SettingsRepository.useServerStorage）判定用；两个单键 Flow 各 .first()
     * 有撕裂窗口（B12-P2-3 只修了写侧原子），快照内两键来自同一次 Preferences 发出。
     */
    suspend fun currentStorageTypeAndApiBaseUrl(): Pair<String, String> {
        val prefs = context.settingsDataStore.data.first()
        return prefs[Keys.STORAGE_TYPE].orEmpty() to migrateLegacyDomain(prefs[Keys.API_BASE_URL].orEmpty())
    }

    /**
     * 读 M3U_URL 的原始存值（不带默认值）：键从未写过时返回 ""。
     * 仅供 RnMigration 的“原生侧仍空白才导入”守卫用——m3uUrl Flow 在键缺失时
     * 返回内置默认值，直接拿它判断会误判“原生侧已配”，旧 RN 端的自定义 M3U
     * 就永远导不进来。
     */
    suspend fun currentRawM3uUrl(): String {
        return context.settingsDataStore.data.first()[Keys.M3U_URL].orEmpty()
    }

    suspend fun setAuthCookies(value: String) {
        context.settingsDataStore.edit { it[Keys.AUTH_COOKIES] = value }
    }

    suspend fun setStorageType(value: String) {
        context.settingsDataStore.edit { it[Keys.STORAGE_TYPE] = value }
    }

    suspend fun setServerConfigFetched(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.SERVER_CONFIG_FETCHED] = value }
    }

    suspend fun setApiBaseUrl(value: String) {
        context.settingsDataStore.edit { it[Keys.API_BASE_URL] = value }
    }

    suspend fun setM3uUrl(value: String) {
        context.settingsDataStore.edit { it[Keys.M3U_URL] = value }
    }

    /** 第 76 轮 v2.0.15：读 Assrt 令牌（空串 = 未填）。 */
    suspend fun currentAssrtToken(): String {
        return context.settingsDataStore.data.first()[Keys.ASSRT_TOKEN].orEmpty()
    }

    /** 第 76 轮 v2.0.15：存 Assrt 令牌。 */
    suspend fun setAssrtToken(value: String) {
        context.settingsDataStore.edit { it[Keys.ASSRT_TOKEN] = value }
    }

    /**
     * B12-P2-3：源地址三键一次原子写——新 apiBaseUrl / m3uUrl 与 StorageType
     * 清空（type="" + serverConfigFetched=false）在同一个 edit {} 里落盘；
     * 旧实现是三次独立写，中间窗口里新地址配旧 StorageType、clearStorageType
     * 自身又是两次独立写，第二写失败还会留下 type="" + fetched=true 的撕裂态。
     * 四键同在 settings 这一个 DataStore 文件里，一次 edit 即原子（写失败时
     * 四键全不落盘，不会只写一半）。clearStorage=false 时只写两个地址。
     */
    suspend fun setSourceAddresses(apiUrl: String, m3uUrl: String, clearStorage: Boolean) {
        context.settingsDataStore.edit {
            it[Keys.API_BASE_URL] = apiUrl
            it[Keys.M3U_URL] = m3uUrl
            if (clearStorage) {
                it[Keys.STORAGE_TYPE] = ""
                it[Keys.SERVER_CONFIG_FETCHED] = false
            }
        }
    }

    suspend fun setRemoteInputEnabled(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.REMOTE_INPUT_ENABLED] = value }
    }

    suspend fun setAutoSkipIntro(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_SKIP_INTRO] = value }
    }

    suspend fun setIntroSkipSeconds(value: Int) {
        context.settingsDataStore.edit { it[Keys.INTRO_SKIP_SECONDS] = value }
    }

    suspend fun setNextEpisodeOverlayEnabled(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.NEXT_EPISODE_OVERLAY_ENABLED] = value }
    }

    suspend fun setIncognitoMode(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.INCOGNITO_MODE] = value }
    }

    suspend fun setSpeedMemory(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.SPEED_MEMORY] = value }
    }

    suspend fun setUpdateLastCheckTime(value: Long) {
        context.settingsDataStore.edit { it[Keys.UPDATE_LAST_CHECK_TIME] = value }
    }

    suspend fun setUpdateSkipVersion(value: String) {
        context.settingsDataStore.edit { it[Keys.UPDATE_SKIP_VERSION] = value }
    }

    suspend fun setLiveLastChannel(value: String) {
        context.settingsDataStore.edit { it[Keys.LIVE_LAST_CHANNEL] = value }
    }

    suspend fun setLiveFavChannels(value: String) {
        context.settingsDataStore.edit { it[Keys.LIVE_FAV_CHANNELS] = value }
    }

    suspend fun setRnMigrationDone(value: Boolean) {
        context.settingsDataStore.edit { it[Keys.RN_MIGRATION_DONE] = value }
    }
}
