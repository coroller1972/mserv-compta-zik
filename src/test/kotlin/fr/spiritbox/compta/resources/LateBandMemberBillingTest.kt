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
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Un musicien qui rejoint un groupe en cours d'année n'est facturé qu'à partir de son trimestre d'entrée :
 * il n'apparaît pas au premier trimestre et ne paie pas la cotisation annuelle.
 */
@QuarkusTest
@QuarkusTestResource(IdentityStub::class)
class LateBandMemberBillingTest {
    @Inject lateinit var database: AgroalDataSource

    private val year = 2092
    private val settings = UUID.randomUUID()
    private val t1 = UUID.randomUUID()
    private val t2 = UUID.randomUUID()
    private val t3 = UUID.randomUUID()
    private val early = UUID.randomUUID()
    private val late = UUID.randomUUID()
    private val token = IdentityStub.token(
        permissions = listOf("MUSICIENS_READ", "GROUPS_READ", "GROUPS_WRITE", "BILLING_READ", "BILLING_PRINT"),
    )

    @Test
    fun `a member who joins in a later term is not billed the annual fee`() {
        database.connection.use { connection ->
            connection.createStatement().use { sql ->
                sql.execute("insert into accounting_year_settings(id,year,teacher_hourly_rate,group_membership_fee) values('$settings',$year,54,30)")
                sql.execute(
                    "insert into term(id,settings_id,name,start_week,end_week,display_order) values" +
                        "('$t1','$settings','T1',1,14,1),('$t2','$settings','T2',15,35,2),('$t3','$settings','T3',36,52,3)",
                )
                sql.execute("insert into musician(id,first_name,last_name) values('$early','Ana','Début'),('$late','Bob','Novembre')")
            }
        }

        // Les deux musiciens sont d'abord inscrits depuis le début de l'année, et les brouillons du T1 sont préparés.
        val bandId = request("""{"year":$year,"name":"Groupe","type":"INDEPENDENT","weekday":"Mardi","memberIds":["$early","$late"]}""")
            .post("/bands")
            .then().statusCode(201)
            .body("memberJoins", empty<Any>())
            .extract().path<String>("id")
        prepareT1().body("musicianId", containsInAnyOrder(early.toString(), late.toString()))

        // Le second est en fait arrivé au T3.
        updateBand(bandId, """["$early","$late"]""", """[{"musicianId":"$late","joinedTermId":"$t3"}]""")
            .body("memberJoins.musicianId", contains(late.toString()))
            .body("memberJoins.joinedTermId", contains(t3.toString()))

        billing(t1)
            .body("studentInvoices.musicianId", contains(early.toString()))
            .body("studentInvoices[0].groupMembershipAmount", equalTo(30.0f))
            .body("totals.groupFees", equalTo(30.0f))
        billing(t3)
            .body("studentInvoices.find { it.musicianId == '$late' }.groupMembershipAmount", equalTo(0.0f))

        // Régénérer le T1 retire le brouillon devenu sans objet.
        prepareT1().body("musicianId", contains(early.toString()))
        given().header("Authorization", "Bearer $token")
            .get("/accounting-years/$year/terms/$t1/documents")
            .then().statusCode(200)
            .body("musicianId", not(hasItem(late.toString())))

        // Une modification qui ne précise pas les trimestres d'entrée conserve ceux des membres restants.
        updateBand(bandId, """["$early","$late"]""", null)
            .body("memberJoins.joinedTermId", contains(t3.toString()))
        request("""{"memberIds":["$early","$late"]}""")
            .put("/bands/$bandId/members")
            .then().statusCode(200)
            .body("memberJoins.joinedTermId", contains(t3.toString()))

        // Le premier trimestre revient à « depuis le début de l'année ».
        updateBand(bandId, """["$early","$late"]""", """[{"musicianId":"$late","joinedTermId":"$t1"}]""")
            .body("memberJoins", empty<Any>())

        // Trimestre d'une autre année ou membre absent de la liste : refusé.
        request("""{"memberIds":["$early"],"memberJoins":[{"musicianId":"$early","joinedTermId":"${UUID.randomUUID()}"}]}""")
            .put("/bands/$bandId/members")
            .then().statusCode(400)
        request("""{"memberIds":["$early"],"memberJoins":[{"musicianId":"$late","joinedTermId":"$t2"}]}""")
            .put("/bands/$bandId/members")
            .then().statusCode(400)

        // Retirer puis réinscrire un musicien le fait repartir du trimestre envoyé.
        request("""{"memberIds":["$early"]}""").put("/bands/$bandId/members").then().statusCode(200)
            .body("memberIds", contains(early.toString()))
            .body("memberJoins", empty<Any>())
        request("""{"memberIds":["$early","$late"],"memberJoins":[{"musicianId":"$late","joinedTermId":"$t2"}]}""")
            .put("/bands/$bandId/members")
            .then().statusCode(200)
            .body("memberJoins.find { it.musicianId == '$late' }.joinedTermId", equalTo(t2.toString()))
            .body("memberJoins.find { it.musicianId == '$early' }", nullValue())
    }

    private fun request(body: String) = given().header("Authorization", "Bearer $token").contentType("application/json").body(body)

    private fun updateBand(bandId: String, memberIds: String, memberJoins: String?) =
        request(
            """{"year":$year,"name":"Groupe","type":"INDEPENDENT","weekday":"Mardi","memberIds":$memberIds""" +
                (memberJoins?.let { ""","memberJoins":$it""" } ?: "") + "}",
        ).put("/bands/$bandId").then().statusCode(200)

    private fun billing(termId: UUID) = given().header("Authorization", "Bearer $token")
        .get("/accounting-years/$year/terms/$termId/billing")
        .then().statusCode(200)

    private fun prepareT1() = given().header("Authorization", "Bearer $token")
        .post("/accounting-years/$year/terms/$t1/student-invoices")
        .then().statusCode(202)
}
