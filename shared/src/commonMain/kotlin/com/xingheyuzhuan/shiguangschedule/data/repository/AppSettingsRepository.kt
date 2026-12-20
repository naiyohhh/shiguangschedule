package com.xingheyuzhuan.shiguangschedule.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.xingheyuzhuan.shiguangschedule.data.db.main.CourseTableConfig
import com.xingheyuzhuan.shiguangschedule.data.db.main.CourseTableConfigDao
import com.xingheyuzhuan.shiguangschedule.data.db.main.CourseTableDao
import com.xingheyuzhuan.shiguangschedule.data.model.AppSettingsModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format
import kotlinx.datetime.format.char
import kotlinx.datetime.isoDayNumber
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.koin.core.annotation.Named
import org.koin.core.annotation.Single
import kotlin.time.Clock

/**
 * 应用配置领域仓库
 *
 * 核心职责：
 * 1. 协调全局偏好设置 (DataStore) 与课表物理配置 (Room) 之间的数据流。
 * 2. 提供时间维度计算算法（周次偏移、日期回溯）。
 */
@Single
class AppSettingsRepository(
    @Named("AppSettings") private val dataStore: DataStore<Preferences>,
    private val courseTableDao: CourseTableDao,
    private val courseTableConfigDao: CourseTableConfigDao,
    @Named("FilesDir") private val filesDir: Path,
    private val fileSystem: FileSystem
) {
    private val DATE_FORMATTER = LocalDate.Format {
        year()
        char('-')
        monthNumber()
        char('-')
        day()
    }

    /**
     * 课表配置模板
     * 当 DataStore 选中的课表在数据库中尚未初始化配置时，以此模板为基础进行创建。
     */
    private val COURSE_CONFIG_TEMPLATE = CourseTableConfig(
        courseTableId = "",
        showWeekends = false,
        semesterStartDate = null,
        semesterTotalWeeks = 20,
        firstDayOfWeek = DayOfWeek.MONDAY.isoDayNumber
    )

    // 应用全局设置 (DataStore)

    /**
     * 获取应用设置数据流。
     */
    fun getAppSettings(): Flow<AppSettingsModel> = dataStore.data.map { prefs ->
        val dbFirstTableId = courseTableDao.getFirstTableOnce()?.id ?: ""

        AppSettingsModel.fromPreferences(prefs, dbFirstTableId)
    }

    /**
     * 获取当前生效的壁纸图片绝对路径字符串。
     * 严格根据深浅色模式独立路径读取，互不干扰。
     *
     * @param isDarkTheme 当前界面是否处于深色模式
     * @return 壁纸文件的绝对路径字符串；若未设置壁纸或文件在磁盘上实际不存在则返回 null。
     */
    suspend fun getActiveWallpaperPath(isDarkTheme: Boolean): String? {
        val appSettings = getAppSettingsOnce()

        val pathSetting = if (isDarkTheme) {
            appSettings.backgroundImagePath.dark
        } else {
            appSettings.backgroundImagePath.light
        }

        val rawPath = pathSetting.takeIf { it.isNotEmpty() } ?: return null

        try {
            val path = rawPath.toPath()
            val absolutePath = if (path.isAbsolute) path else filesDir.resolve(path)

            if (fileSystem.exists(absolutePath)) {
                return absolutePath.toString()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return null
    }

    /**
     * 获取一次性的应用设置快照。
     */
    suspend fun getAppSettingsOnce(): AppSettingsModel {
        return getAppSettings().first()
    }

    /**
     * 判断指定日期是否处于假期（Holiday.isHoliday 为 true）中。
     *
     * @param date 待检测的日期
     * @return 如果该日期匹配到任何一个假期记录，则返回 true；否则返回 false。
     */
    suspend fun isDateInHoliday(date: LocalDate): Boolean {
        val appSettings = getAppSettingsOnce()
        return appSettings.holidays.any { holiday ->
            holiday.isHoliday && holiday.dates.contains(date)
        }
    }

    /**
     * 更新应用设置。
     * 将对象解构并原子化地写入 DataStore。
     */
    suspend fun insertOrUpdateAppSettings(newSettings: AppSettingsModel) {
        dataStore.edit { prefs ->
            prefs[AppSettingsModel.KEY_CURRENT_COURSE_TABLE_ID] = newSettings.currentCourseTableId
            prefs[AppSettingsModel.KEY_REMINDER_ENABLED] = newSettings.reminderEnabled
            prefs[AppSettingsModel.KEY_REMIND_BEFORE_MINUTES] = newSettings.remindBeforeMinutes
            prefs[AppSettingsModel.KEY_HOLIDAYS_JSON] = Json.encodeToString(newSettings.holidays)
            prefs[AppSettingsModel.KEY_SHOW_NON_CURRENT_WEEK_COURSES] = newSettings.showNonCurrentWeekCourses
            prefs[AppSettingsModel.KEY_START_SCREEN] = newSettings.startScreen.value
            prefs[AppSettingsModel.KEY_THEME_MODE] = newSettings.themeMode.value
            prefs[AppSettingsModel.KEY_USE_DYNAMIC_COLOR] = newSettings.useDynamicColor
            prefs[AppSettingsModel.KEY_CUSTOM_LIGHT_PRIMARY] = newSettings.customPrimaryColor.light
            prefs[AppSettingsModel.KEY_CUSTOM_DARK_PRIMARY] = newSettings.customPrimaryColor.dark
            prefs[AppSettingsModel.KEY_BACKGROUND_IMAGE_PATH_LIGHT] = newSettings.backgroundImagePath.light
            prefs[AppSettingsModel.KEY_BACKGROUND_IMAGE_PATH_DARK] = newSettings.backgroundImagePath.dark
            prefs[AppSettingsModel.KEY_DEVELOPER_MODE_ENABLED] = newSettings.developerModeEnabled
            prefs[AppSettingsModel.KEY_AUTO_SYNC_CALENDAR_TARGETS] = newSettings.autoSyncCalendarTargets.map { it.value }.toSet()
        }
    }

    /**
     * 导出备份设置字典。
     * 自动遍历 BACKUP_KEYS 白名单及平台扩展设置键，提取 DataStore 中现存的原始偏好键值字符串。
     * （壁纸图片本机路径按用户需求不纳入备份）
     */
    suspend fun getAppSettingsBackupMap(): Map<String, String> {
        val prefs = dataStore.data.first()
        val result = mutableMapOf<String, String>()

        val allBackupKeys = AppSettingsModel.BACKUP_KEYS + PLATFORM_EXTRA_BACKUP_KEYS
        allBackupKeys.forEach { key ->
            if (prefs.contains(key)) {
                val value = prefs[key] ?: return@forEach
                result[key.name] = if (value is Set<*>) {
                    Json.encodeToString(value.filterIsInstance<String>())
                } else {
                    value.toString()
                }
            }
        }
        return result
    }

    /**
     * 从备份中恢复设置。
     * 严格根据 BACKUP_KEYS 白名单及平台扩展设置键自动类型强转并更新 DataStore，绝不污染非白名单项。
     */
    suspend fun restoreAppSettingsFromBackupMap(backupMap: Map<String, String>) {
        dataStore.edit { prefs ->
            AppSettingsModel.BACKUP_KEYS.forEach { key ->
                val strValue = backupMap[key.name] ?: return@forEach

                when (key) {
                    AppSettingsModel.KEY_CURRENT_COURSE_TABLE_ID -> {
                        prefs[AppSettingsModel.KEY_CURRENT_COURSE_TABLE_ID] = strValue
                    }
                    AppSettingsModel.KEY_REMINDER_ENABLED -> {
                        strValue.toBooleanStrictOrNull()?.let { prefs[AppSettingsModel.KEY_REMINDER_ENABLED] = it }
                    }
                    AppSettingsModel.KEY_REMIND_BEFORE_MINUTES -> {
                        strValue.toIntOrNull()?.let { prefs[AppSettingsModel.KEY_REMIND_BEFORE_MINUTES] = it }
                    }
                    AppSettingsModel.KEY_HOLIDAYS_JSON -> {
                        prefs[AppSettingsModel.KEY_HOLIDAYS_JSON] = strValue
                    }
                    AppSettingsModel.KEY_SHOW_NON_CURRENT_WEEK_COURSES -> {
                        strValue.toBooleanStrictOrNull()?.let { prefs[AppSettingsModel.KEY_SHOW_NON_CURRENT_WEEK_COURSES] = it }
                    }
                    AppSettingsModel.KEY_START_SCREEN -> {
                        prefs[AppSettingsModel.KEY_START_SCREEN] = strValue
                    }
                    AppSettingsModel.KEY_THEME_MODE -> {
                        prefs[AppSettingsModel.KEY_THEME_MODE] = strValue
                    }
                    AppSettingsModel.KEY_USE_DYNAMIC_COLOR -> {
                        strValue.toBooleanStrictOrNull()?.let { prefs[AppSettingsModel.KEY_USE_DYNAMIC_COLOR] = it }
                    }
                    AppSettingsModel.KEY_CUSTOM_LIGHT_PRIMARY -> {
                        strValue.toLongOrNull()?.let { prefs[AppSettingsModel.KEY_CUSTOM_LIGHT_PRIMARY] = it }
                    }
                    AppSettingsModel.KEY_CUSTOM_DARK_PRIMARY -> {
                        strValue.toLongOrNull()?.let { prefs[AppSettingsModel.KEY_CUSTOM_DARK_PRIMARY] = it }
                    }
                    AppSettingsModel.KEY_DEVELOPER_MODE_ENABLED -> {
                        strValue.toBooleanStrictOrNull()?.let { prefs[AppSettingsModel.KEY_DEVELOPER_MODE_ENABLED] = it }
                    }
                    AppSettingsModel.KEY_AUTO_SYNC_CALENDAR_TARGETS -> {
                        runCatching { Json.decodeFromString<List<String>>(strValue).toSet() }
                            .getOrNull()
                            ?.let { prefs[AppSettingsModel.KEY_AUTO_SYNC_CALENDAR_TARGETS] = it }
                    }
                }
            }

            // 同步恢复 Android 平台专属的提醒自动化设置（若备份中存在）
            backupMap[KEY_AUTO_CONTROL_MODE.name]?.let { prefs[KEY_AUTO_CONTROL_MODE] = it }
            backupMap[KEY_COMPAT_WEARABLE_SYNC.name]?.toBooleanStrictOrNull()?.let { prefs[KEY_COMPAT_WEARABLE_SYNC] = it }
            backupMap[KEY_AUTO_MODE_START_OFFSET_MINUTES.name]?.toIntOrNull()?.let { prefs[KEY_AUTO_MODE_START_OFFSET_MINUTES] = it }
            backupMap[KEY_AUTO_MODE_END_OFFSET_MINUTES.name]?.toIntOrNull()?.let { prefs[KEY_AUTO_MODE_END_OFFSET_MINUTES] = it }
        }
    }

    private companion object {
        // 与 AndroidAppSettingsModel 保持一致的偏好键（KMP 共享层按名称读写，避免依赖平台类）
        val KEY_AUTO_CONTROL_MODE = androidx.datastore.preferences.core.stringPreferencesKey("auto_control_mode")
        val KEY_COMPAT_WEARABLE_SYNC = androidx.datastore.preferences.core.booleanPreferencesKey("compat_wearable_sync")
        val KEY_AUTO_MODE_START_OFFSET_MINUTES = androidx.datastore.preferences.core.intPreferencesKey("auto_mode_start_offset_minutes")
        val KEY_AUTO_MODE_END_OFFSET_MINUTES = androidx.datastore.preferences.core.intPreferencesKey("auto_mode_end_offset_minutes")

        val PLATFORM_EXTRA_BACKUP_KEYS: Set<Preferences.Key<*>> = setOf(
            KEY_AUTO_CONTROL_MODE,
            KEY_COMPAT_WEARABLE_SYNC,
            KEY_AUTO_MODE_START_OFFSET_MINUTES,
            KEY_AUTO_MODE_END_OFFSET_MINUTES
        )
    }

    // 课表具体物理配置 (Room)

    /**
     * 根据课表ID获取一次性配置快照。
     */
    suspend fun getCourseConfigOnce(tableId: String): CourseTableConfig? {
        return courseTableConfigDao.getConfigOnce(tableId)
    }

    /**
     * 根据课表ID实时获取配置数据流。
     */
    fun getCourseTableConfigFlow(courseTableId: String): Flow<CourseTableConfig?> {
        return courseTableConfigDao.getConfigById(courseTableId)
    }

    /**
     * 更新或插入特定课表的物理配置。
     */
    suspend fun insertOrUpdateCourseConfig(newConfig: CourseTableConfig) {
        val constrainedConfig = when {
            newConfig.firstDayOfWeek == DayOfWeek.SUNDAY.isoDayNumber -> {
                newConfig.copy(showWeekends = true)
            }
            !newConfig.showWeekends -> {
                newConfig.copy(firstDayOfWeek = DayOfWeek.MONDAY.isoDayNumber)
            }
            else -> newConfig
        }
        courseTableConfigDao.insertOrUpdate(constrainedConfig)
    }

    // 业务算法 (时间、周次计算)

    /**
     * 核心周次偏移算法。
     */
    fun getWeekIndexAtDate(
        targetDate: LocalDate,
        startDateStr: String?,
        firstDayOfWeekInt: Int
    ): Int? {
        if (startDateStr.isNullOrEmpty()) return null
        return try {
            val targetFirstDayOfWeek = DayOfWeek(firstDayOfWeekInt)
            val parsedStartDate = LocalDate.parse(startDateStr, DATE_FORMATTER)

            val alignedStartDate = getPreviousOrSameDayOfWeek(parsedStartDate, targetFirstDayOfWeek)
            val alignedTargetDate = getPreviousOrSameDayOfWeek(targetDate, targetFirstDayOfWeek)

            val diffDays = alignedTargetDate.toEpochDays() - alignedStartDate.toEpochDays()
            val diffWeeks = (diffDays / 7).toInt()
            diffWeeks + 1
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * 基于当前数据库/DataStore状态计算当前自然周次。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun calculateCurrentWeekFromDb(): Flow<Int?> = getAppSettings().flatMapLatest { appSettings ->
        val currentCourseId = appSettings.currentCourseTableId.ifEmpty {
            return@flatMapLatest flowOf(null)
        }
        courseTableConfigDao.getConfigById(currentCourseId).map { config ->
            if (config == null) return@map null
            val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
            val rawWeek = getWeekIndexAtDate(
                targetDate = today,
                startDateStr = config.semesterStartDate,
                firstDayOfWeekInt = config.firstDayOfWeek
            ) ?: return@map null
            if (rawWeek in 1..config.semesterTotalWeeks) rawWeek else null
        }
    }

    /**
     * 根据目标周数反推开学日期。
     */
    suspend fun setSemesterStartDateFromWeek(week: Int?) {
        val appSettings = getAppSettingsOnce()
        val currentCourseId = appSettings.currentCourseTableId.ifEmpty { return }

        val currentConfig = courseTableConfigDao.getConfigOnce(currentCourseId)
            ?: COURSE_CONFIG_TEMPLATE.copy(courseTableId = currentCourseId)

        val newStartDate = if (week != null) {
            calculateSemesterStartDate(week, currentConfig.firstDayOfWeek)
        } else {
            null
        }

        val updatedConfig = currentConfig.copy(semesterStartDate = newStartDate)
        courseTableConfigDao.insertOrUpdate(updatedConfig)
    }

    /**
     * 辅助函数：根据目标周数反推开学日期。
     */
    private fun calculateSemesterStartDate(week: Int, firstDayOfWeekInt: Int): String {
        val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
        val firstDayOfWeek = DayOfWeek(firstDayOfWeekInt)
        val startOfThisWeek = getPreviousOrSameDayOfWeek(today, firstDayOfWeek)
        val daysToSubtract = (week - 1) * 7
        val semesterStartDate = LocalDate.fromEpochDays(startOfThisWeek.toEpochDays() - daysToSubtract)
        return semesterStartDate.format(DATE_FORMATTER)
    }

    /**
     * 对齐日期到指定每周首日的指定星期几。
     */
    private fun getPreviousOrSameDayOfWeek(date: LocalDate, targetDayOfWeek: DayOfWeek): LocalDate {
        val currentDay = date.dayOfWeek.isoDayNumber
        val targetDay = targetDayOfWeek.isoDayNumber
        val daysToSubtract = if (currentDay >= targetDay) {
            currentDay - targetDay
        } else {
            7 - (targetDay - currentDay)
        }
        return LocalDate.fromEpochDays(date.toEpochDays() - daysToSubtract)
    }
}