package de.mimuc.senseeverything.contentextraction

import de.mimuc.senseeverything.db.AppDatabase
import de.mimuc.senseeverything.db.models.LogData
import de.mimuc.senseeverything.db.models.LogDataFlag
import de.mimuc.senseeverything.sensor.implementation.UITreeSensor

/** [ExtractionStore] on the app database. Blocking, call it off the main thread. */
class RoomExtractionStore(database: AppDatabase) : ExtractionStore {
    private val dao = database.logDataDao()

    override fun nextUnhandledRow(): StoredRow? =
        dao.nextWithoutFlag(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED)
            ?.let { StoredRow(it.id, it.data.orEmpty(), it.timestamp) }

    override fun nextUnhandledRows(limit: Int): List<StoredRow> =
        dao.nextWithoutFlagBatch(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED, limit)
            .map { StoredRow(it.id, it.data.orEmpty(), it.timestamp) }

    override fun unhandledRowsInRange(startMs: Long, endMs: Long): List<StoredRow> =
        dao.unhandledWithoutFlagInRange(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED, startMs, endMs)
            .map { StoredRow(it.id, it.data.orEmpty(), it.timestamp) }

    override fun unhandledRowsByIds(rowIds: List<Int>): List<StoredRow> {
        if (rowIds.isEmpty()) return emptyList()
        val out = mutableListOf<StoredRow>()
        for (chunk in rowIds.chunked(SQLITE_BIND_CHUNK)) {
            out += dao.unhandledWithoutFlagByIds(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED, chunk)
                .map { StoredRow(it.id, it.data.orEmpty(), it.timestamp) }
        }
        return out.sortedWith(compareBy<StoredRow> { it.timestamp }.thenBy { it.id })
    }

    override fun saveHandled(rowId: Int, readings: List<LogData>) =
        dao.insertAndFlag(readings, rowId, FLAG_EXTRACTION_HANDLED)

    override fun flagRows(rowIds: List<Int>) {
        if (rowIds.isEmpty()) return
        for (chunk in rowIds.chunked(SQLITE_BIND_CHUNK)) {
            dao.insertFlags(*chunk.map { LogDataFlag(it, FLAG_EXTRACTION_HANDLED) }.toTypedArray())
        }
    }

    override fun flagAllUnhandled(): Int {
        val count = dao.countWithoutFlag(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED)
        dao.flagAll(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED)
        return count
    }

    override fun countUnhandled(): Int =
        dao.countWithoutFlag(UITreeSensor.NAME, FLAG_EXTRACTION_HANDLED)

    companion object {
        private const val SQLITE_BIND_CHUNK = 500
    }
}
