package fr.spiritbox.compta.services

import fr.spiritbox.compta.Mapper
import fr.spiritbox.compta.domain.BandEntity
import fr.spiritbox.compta.domain.BandMemberEntity
import fr.spiritbox.compta.domain.BandType
import fr.spiritbox.compta.domain.MusicianEntity
import fr.spiritbox.compta.domain.TeacherEntity
import fr.spiritbox.compta.openapi.model.Band
import fr.spiritbox.compta.openapi.model.BandMembers
import fr.spiritbox.compta.openapi.model.BandMemberJoin
import fr.spiritbox.compta.openapi.model.BandMemberLeave
import fr.spiritbox.compta.domain.TermEntity
import fr.spiritbox.compta.repositories.BandMemberRepository
import fr.spiritbox.compta.repositories.BandRepository
import fr.spiritbox.compta.repositories.AccountingYearSettingsRepository
import fr.spiritbox.compta.repositories.MusicianRepository
import fr.spiritbox.compta.repositories.TeacherRepository
import fr.spiritbox.compta.repositories.TeacherInvoiceAttendanceAllocationRepository
import fr.spiritbox.compta.domain.AttendanceEntityType
import fr.spiritbox.compta.utils.PanacheCoroutine
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.core.Response
import fr.spiritbox.compta.domain.AccountingYearSettingsEntity
import java.time.LocalTime
import java.util.*

@ApplicationScoped
class BandService(
    private val bandRepository: BandRepository,
    private val bandMemberRepository: BandMemberRepository,
    private val teacherRepository: TeacherRepository,
    private val musicianRepository: MusicianRepository,
    private val accountingYearSettingsRepository: AccountingYearSettingsRepository,
    private val allocationRepository: TeacherInvoiceAttendanceAllocationRepository,
    private val lifecycleService: AccountingYearLifecycleService,
    private val scheduleService: ScheduleService,
    private val panacheCoroutine: PanacheCoroutine,
    private val mapper: Mapper
) {

    suspend fun bands(year: Int): List<Band> = panacheCoroutine.withSession {
        val bands = bandRepository.listWithMembersByYear(year).awaitSuspending()

        bands.map { mapper.run { it.toDto() } }
    }

    suspend fun createBand(band: Band): Band = panacheCoroutine.withTransaction {
        if (band.id != null) {
            throw BadRequestException("Band id must not be provided when creating a band.")
        }

        val settings = getSettings(requireYear(band.year))
        lifecycleService.requireStructureMutable(settings)
        val startTime = requirePlacement(settings, null, band)
        val entity = BandEntity().apply {
            this.settings = settings
            name = band.name
            type = BandType.valueOf(band.type.name)
            teacher = band.teacherId?.let { getTeacher(it) }
            weekday = band.weekday
            this.startTime = startTime
            durationMinutes = requireDuration(band)
        }
        bandRepository.persist(entity).awaitSuspending()
        replaceMembers(entity, band.memberIds, band.memberJoins, band.memberLeaves)

        mapper.run { getBand(requireNotNull(entity.id)).toDto() }
    }

    suspend fun deleteBand(id: UUID): Unit = panacheCoroutine.withTransaction {
        val entity = getBandForUpdate(id)
        lifecycleService.requireStructureMutable(entity.settings)
        requireNotAllocated(entity)
        val deleted = bandRepository.delete("id", id).awaitSuspending()
        if (deleted == 0L) {
            throw NotFoundException("Band $id was not found.")
        }
    }

    suspend fun replaceBandMembers(id: UUID, bandMembers: BandMembers): Band = panacheCoroutine.withTransaction {
        val entity = getBandForUpdate(id)
        lifecycleService.requireStructureMutable(entity.settings)
        replaceMembers(entity, bandMembers.memberIds, bandMembers.memberJoins, bandMembers.memberLeaves)

        mapper.run { getBand(id).toDto() }
    }

    suspend fun updateBand(id: UUID, band: Band): Band = panacheCoroutine.withTransaction {
        if (band.id != null && band.id != id) {
            throw BadRequestException("Path band id $id does not match payload band id ${band.id}.")
        }

        val entity = getBandForUpdate(id)
        lifecycleService.requireStructureMutable(entity.settings)
        requireSameYear(entity, requireYear(band.year))
        if (entity.teacher?.id != band.teacherId || entity.type.name != band.type.name) requireNotAllocated(entity)
        val startTime = requirePlacement(entity.settings, id, band)
        entity.name = band.name
        entity.type = BandType.valueOf(band.type.name)
        entity.teacher = band.teacherId?.let { getTeacher(it) }
        entity.weekday = band.weekday
        entity.startTime = startTime
        entity.durationMinutes = requireDuration(band)
        replaceMembers(entity, band.memberIds, band.memberJoins, band.memberLeaves)

        mapper.run { getBand(id).toDto() }
    }

    /** Heure de début validée (grille, plage, chevauchements), ou null si le groupe reste « à placer ». */
    private suspend fun requirePlacement(settings: AccountingYearSettingsEntity, id: UUID?, band: Band): LocalTime? {
        val startTime = band.startTime?.let(scheduleService::parseStartTime) ?: return null
        val weekday = band.weekday ?: throw BadRequestException("A band start time requires a weekday.")
        scheduleService.requireAvailable(
            settings,
            scheduleService.bandOccupation(settings, id, band.name, BandType.valueOf(band.type.name), weekday, startTime, requireDuration(band)),
        )
        return startTime
    }

    /** 75 ou 90 minutes pour un groupe (90 par défaut) ; null pour un atelier. */
    private fun requireDuration(band: Band): Int? {
        if (band.type.name == BandType.WORKSHOP.name) return null
        val minutes = band.durationMinutes ?: DEFAULT_GROUP_MINUTES
        if (minutes !in SlotRules.GROUP_DURATIONS) throw BadRequestException("A group lasts 75 or 90 minutes.")
        return minutes
    }

    private suspend fun getTeacher(id: UUID): TeacherEntity =
        teacherRepository.find("id", id).firstResult().awaitSuspending()
            ?: throw NotFoundException("Teacher $id was not found.")

    private suspend fun getSettings(year: Int) = accountingYearSettingsRepository.findByYearWithTerms(year)
        .awaitSuspending()
        ?: throw NotFoundException("Accounting year $year was not found.")

    private fun requireSameYear(entity: BandEntity, year: Int) {
        if (entity.settings.year != year) {
            throw BadRequestException("Band year ${entity.settings.year} cannot be changed to $year.")
        }
    }

    private fun requireYear(year: Int?): Int = year
        ?: throw BadRequestException("Band year is required.")

    private suspend fun getBand(id: UUID): BandEntity =
        bandRepository.findByIdWithMembers(id).awaitSuspending()
            ?: throw NotFoundException("Band $id was not found.")

    private suspend fun getBandForUpdate(id: UUID): BandEntity =
        bandRepository.findByIdWithMembers(id).awaitSuspending()
            ?: throw NotFoundException("Band $id was not found.")

    private suspend fun requireNotAllocated(band: BandEntity) {
        val id = requireNotNull(band.id)
        if (allocationRepository.countActiveByTarget(AttendanceEntityType.WORKSHOP, id).awaitSuspending() > 0) {
            throw ClientErrorException("A workshop with paid attendance cannot be deleted or reassigned.", Response.Status.CONFLICT)
        }
    }

    /**
     * Aligne les membres du groupe sans recréer ceux qui restent, pour garder leurs trimestres d'entrée et de sortie.
     * [memberIds] liste les membres actuels. [memberJoins] donne le trimestre d'entrée des membres arrivés en cours
     * d'année ; absent, chacun garde le sien et les nouveaux comptent depuis le début de l'année. [memberLeaves] liste
     * les anciens membres avec leur trimestre de sortie ; absent, les anciens membres sont conservés et un membre retiré
     * de [memberIds] est supprimé comme s'il n'avait jamais été membre.
     */
    private suspend fun replaceMembers(
        band: BandEntity,
        memberIds: List<UUID>,
        memberJoins: List<BandMemberJoin>?,
        memberLeaves: List<BandMemberLeave>?,
    ) {
        requireNotNull(band.id) { "Cannot replace members before band is persisted." }
        val currentIds = memberIds.distinct()
        val yearTerms = if (memberJoins.isNullOrEmpty() && memberLeaves.isNullOrEmpty()) emptyList()
        else getSettings(band.settings.year).terms // non chargés avec le groupe
        val leftTerms = memberLeaves?.let { resolveLeftTerms(band, yearTerms, currentIds, it) }
        val formerIds = leftTerms?.keys?.toList()
            ?: band.members.filter { it.leftTerm != null && it.musician.id !in currentIds }.mapNotNull { it.musician.id }
        val ids = (currentIds + formerIds).distinct()
        val musicians = getMusicians(ids)
        val joinedTerms = memberJoins?.let { resolveJoinedTerms(band, yearTerms, ids, it) }

        val existingByMusician = band.members.associateBy { requireNotNull(it.musician.id) }
        band.members.filter { it.musician.id !in ids }.forEach { bandMemberRepository.delete(it).awaitSuspending() }
        val members = musicians.map { musician ->
            val musicianId = requireNotNull(musician.id)
            val member = existingByMusician[musicianId] ?: BandMemberEntity().apply {
                this.band = band
                this.musician = musician
            }
            when {
                musicianId in currentIds -> member.leftTerm = null
                leftTerms != null -> member.leftTerm = leftTerms.getValue(musicianId)
            }
            if (joinedTerms != null) member.joinedTerm = joinedTerms[musicianId]
            val left = member.leftTerm
            val joined = member.joinedTerm
            if (left != null && joined != null && left.displayOrder <= joined.displayOrder) {
                throw BadRequestException("Musician $musicianId cannot leave the band before joining it.")
            }
            if (member.id == null) bandMemberRepository.persist(member).awaitSuspending()
            member
        }
        band.members = members.toMutableList()
    }

    /** Trimestre d'entrée par musicien ; le premier trimestre de l'année revient à « depuis le début » (null). */
    private fun resolveJoinedTerms(band: BandEntity, yearTerms: List<TermEntity>, memberIds: List<UUID>, joins: List<BandMemberJoin>): Map<UUID, TermEntity?> {
        requireUniqueMusicians(joins.map { it.musicianId }, "entry")
        val firstTermId = firstTerm(yearTerms)?.id
        return joins.associate { join ->
            if (join.musicianId !in memberIds) throw BadRequestException("Musician ${join.musicianId} has an entry term but is not a member.")
            join.musicianId to yearTerm(band, yearTerms, join.joinedTermId).takeIf { it.id != firstTermId }
        }
    }

    /**
     * Trimestre de sortie par ancien membre. Une sortie au premier trimestre revient à n'avoir jamais été membre :
     * le musicien est alors retiré du groupe.
     */
    private fun resolveLeftTerms(band: BandEntity, yearTerms: List<TermEntity>, currentIds: List<UUID>, leaves: List<BandMemberLeave>): Map<UUID, TermEntity> {
        requireUniqueMusicians(leaves.map { it.musicianId }, "leaving")
        val firstTermId = firstTerm(yearTerms)?.id
        return leaves.mapNotNull { leave ->
            if (leave.musicianId in currentIds) throw BadRequestException("Musician ${leave.musicianId} cannot be both a current and a former member.")
            val term = yearTerm(band, yearTerms, leave.leftTermId)
            if (term.id == firstTermId) null else leave.musicianId to term
        }.toMap()
    }

    private fun firstTerm(terms: List<TermEntity>) =
        terms.minWithOrNull(compareBy<TermEntity> { it.displayOrder }.thenBy { it.startWeek })

    private fun yearTerm(band: BandEntity, yearTerms: List<TermEntity>, termId: UUID) =
        yearTerms.firstOrNull { it.id == termId }
            ?: throw BadRequestException("Term $termId does not belong to accounting year ${band.settings.year}.")

    private fun requireUniqueMusicians(ids: List<UUID>, kind: String) {
        val duplicates = ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (duplicates.isNotEmpty()) throw BadRequestException("A member has several $kind terms: ${duplicates.joinToString()}.")
    }

    private suspend fun getMusicians(ids: List<UUID>): List<MusicianEntity> {
        if (ids.isEmpty()) {
            return emptyList()
        }

        val musicians = musicianRepository.find("id in ?1", ids).list().awaitSuspending()
        val foundIds = musicians.mapNotNull { it.id }.toSet()
        val missingIds = ids.filterNot { it in foundIds }
        if (missingIds.isNotEmpty()) {
            throw NotFoundException("Musicians were not found: ${missingIds.joinToString()}.")
        }

        return ids.map { id -> musicians.first { it.id == id } }
    }
}
