package fr.spiritbox.compta.domain

import io.quarkus.hibernate.reactive.panache.kotlin.PanacheEntityBase
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import org.hibernate.annotations.CreationTimestamp
import java.time.Instant
import java.util.*

@Entity
@Table(
    name = "band_member",
    uniqueConstraints = [
        UniqueConstraint(name = "uk_band_member_band_musician", columnNames = ["band_id", "musician_id"]),
    ],
    indexes = [
        Index(name = "idx_band_member_band", columnList = "band_id"),
        Index(name = "idx_band_member_musician", columnList = "musician_id"),
    ],
)
open class BandMemberEntity : PanacheEntityBase {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    open var id: UUID? = null

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "band_id", nullable = false)
    open lateinit var band: BandEntity

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "musician_id", nullable = false)
    open lateinit var musician: MusicianEntity

    /** Trimestre d'entrée dans le groupe ; null pour un membre présent depuis le début de l'année. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "joined_term_id")
    open var joinedTerm: TermEntity? = null

    /** Premier trimestre où le musicien n'est plus membre ; null pour un membre actuel. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "left_term_id")
    open var leftTerm: TermEntity? = null

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    open var createdAt: Instant? = null
}


