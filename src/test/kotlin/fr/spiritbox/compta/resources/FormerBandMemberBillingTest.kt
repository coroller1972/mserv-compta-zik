package fr.spiritbox.compta.resources

import fr.spiritbox.compta.security.IdentityStub
import io.agroal.api.AgroalDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.containsInAnyOrder
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Un musicien qui quitte un groupe reste compté, avec sa cotisation, dans les trimestres précédant sa sortie :
 * les chiffres d'un trimestre déjà facturé ne changent pas quand il part.
 */
@QuarkusTest
@QuarkusTestResource(IdentityStub::class)
class FormerBandMemberBillingTest {
    @Inject lateinit var database: AgroalDataSource

    private val year = 2098
    private val settings = UUID.randomUUID()
    private val t1 = UUID.randomUUID()
    private val t2 = UUID.randomUUID()
    private val t3 = UUID.randomUUID()
    private val stays = UUID.randomUUID()
    private val leaves = UUID.randomUUID()
    private val former = UUID.randomUUID()
    private val token = IdentityStub.token(
        permissions = listOf("MUSICIENS_READ", "GROUPS_READ", "GROUPS_WRITE", "BILLING_READ"),
    )

    @Test
    fun `a member who leaves keeps the annual fee of the terms before leaving`() {
        database.connection.use { connection ->
            connection.createStatement().use { sql ->
                sql.execute("insert into accounting_year_settings(id,year,teacher_hourly_rate,group_membership_fee) values('$settings',$year,54,30)")
                sql.execute(
                    "insert into term(id,settings_id,name,start_week,end_week,display_order) values" +
                        "('$t1','$settings','T1',1,14,1),('$t2','$settings','T2',15,35,2),('$t3','$settings','T3',36,52,3)",
                )
                sql.execute("insert into musician(id,first_name,last_name) values('$stays','Ana','Reste'),('$leaves','Bob','Part'),('$former','Chloé','Ancienne')")
            }
        }
        val bandId = request("""{"year":$year,"name":"Groupe","type":"INDEPENDENT","weekday":"Mardi","memberIds":["$stays","$leaves"]}""")
            .post("/bands")
            .then().statusCode(201)
            .body("memberLeaves", empty<Any>())
            .extract().path<String>("id")

        // Bob quitte le groupe au T2 : il n'est plus membre actuel mais garde sa cotisation au T1.
        members("""{"memberIds":["$stays"],"memberLeaves":[{"musicianId":"$leaves","leftTermId":"$t2"}]}""")
            .body("memberIds", contains(stays.toString()))
            .body("memberLeaves.musicianId", contains(leaves.toString()))
            .body("memberLeaves.leftTermId", contains(t2.toString()))
        billing(t1)
            .body("studentInvoices.musicianId", containsInAnyOrder(stays.toString(), leaves.toString()))
            .body("studentInvoices.find { it.musicianId == '$leaves' }.groupMembershipAmount", equalTo(30.0f))
            .body("totals.groupFees", equalTo(60.0f))
        billing(t2).body("studentInvoices.musicianId", not(hasItem(leaves.toString())))

        // Une modification qui ne précise pas les anciens membres les conserve.
        members("""{"memberIds":["$stays"]}""")
            .body("memberLeaves.musicianId", contains(leaves.toString()))

        // Un ancien membre peut être déclaré directement (départ antérieur à cette version).
        members("""{"memberIds":["$stays"],"memberLeaves":[{"musicianId":"$leaves","leftTermId":"$t2"},{"musicianId":"$former","leftTermId":"$t3"}]}""")
            .body("memberLeaves.musicianId", containsInAnyOrder(leaves.toString(), former.toString()))
        billing(t2).body("studentInvoices.musicianId", hasItem(former.toString()))
        billing(t3).body("studentInvoices.musicianId", not(hasItem(former.toString())))

        // Sortie au premier trimestre : jamais membre, retiré du groupe.
        members("""{"memberIds":["$stays"],"memberLeaves":[{"musicianId":"$leaves","leftTermId":"$t1"},{"musicianId":"$former","leftTermId":"$t3"}]}""")
            .body("memberLeaves.musicianId", contains(former.toString()))
        billing(t1).body("studentInvoices.musicianId", not(hasItem(leaves.toString())))

        // Incohérences refusées : membre actuel et ancien à la fois, sortie avant ou pendant le trimestre d'entrée.
        request("""{"memberIds":["$stays"],"memberLeaves":[{"musicianId":"$stays","leftTermId":"$t2"}]}""")
            .put("/bands/$bandId/members").then().statusCode(400)
        request("""{"memberIds":["$stays"],"memberJoins":[{"musicianId":"$former","joinedTermId":"$t3"}],"memberLeaves":[{"musicianId":"$former","leftTermId":"$t2"}]}""")
            .put("/bands/$bandId/members").then().statusCode(400)
        request("""{"memberIds":["$stays"],"memberJoins":[{"musicianId":"$former","joinedTermId":"$t3"}],"memberLeaves":[{"musicianId":"$former","leftTermId":"$t3"}]}""")
            .put("/bands/$bandId/members").then().statusCode(400)
        request("""{"memberIds":["$stays"],"memberLeaves":[{"musicianId":"$former","leftTermId":"${UUID.randomUUID()}"}]}""")
            .put("/bands/$bandId/members").then().statusCode(400)

        // Entré au T2 puis sorti au T3 : compté au T2 seulement, sans cotisation.
        members("""{"memberIds":["$stays"],"memberJoins":[{"musicianId":"$former","joinedTermId":"$t2"}],"memberLeaves":[{"musicianId":"$former","leftTermId":"$t3"}]}""")
            .body("memberJoins.musicianId", contains(former.toString()))
        billing(t1).body("studentInvoices.musicianId", not(hasItem(former.toString())))
        billing(t2).body("studentInvoices.find { it.musicianId == '$former' }.groupMembershipAmount", equalTo(0.0f))

        // Revenir dans le groupe en fait de nouveau un membre actuel ; une liste vide supprime les anciens membres.
        members("""{"memberIds":["$stays","$former"],"memberLeaves":[]}""")
            .body("memberIds", containsInAnyOrder(stays.toString(), former.toString()))
            .body("memberLeaves", empty<Any>())
        members("""{"memberIds":["$stays"],"memberLeaves":[]}""")
            .body("memberIds", contains(stays.toString()))
            .body("memberLeaves", empty<Any>())
            .body("memberJoins", empty<Any>())
    }

    private fun request(body: String) = given().header("Authorization", "Bearer $token").contentType("application/json").body(body)

    private fun members(body: String) = request(body).put("/bands/${bandId()}/members").then().statusCode(200)

    private var cachedBandId: String? = null
    private fun bandId(): String = cachedBandId ?: given().header("Authorization", "Bearer $token")
        .get("/bands?year=$year").then().statusCode(200).extract().path<String>("[0].id").also { cachedBandId = it }

    private fun billing(termId: UUID) = given().header("Authorization", "Bearer $token")
        .get("/accounting-years/$year/terms/$termId/billing")
        .then().statusCode(200)
}
