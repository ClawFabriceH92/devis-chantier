package com.trucdecomptable.devischantier

import com.trucdecomptable.devischantier.data.Statut
import com.trucdecomptable.devischantier.devis.OperationsDevis
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Le tableau de transitions est la règle unique de l'accueil, du détail et de
 * l'activité : ces tests empêchent les trois de diverger de nouveau (revue 2.2).
 */
class CycleDeVieDevisTest {

    @Test
    fun un_devis_refuse_ou_expire_ne_peut_plus_etre_facture() {
        assertFalse(OperationsDevis.Action.FACTURE in OperationsDevis.transitions(Statut.REFUSE))
        assertFalse(OperationsDevis.Action.FACTURE in OperationsDevis.transitions(Statut.EXPIRE))
        assertFalse(OperationsDevis.Action.FACTURE in OperationsDevis.transitions(Statut.ENVOYE))
    }

    @Test
    fun la_facturation_suit_l_acceptation() {
        assertTrue(OperationsDevis.Action.FACTURE in OperationsDevis.transitions(Statut.ACCEPTE))
        assertTrue(OperationsDevis.Action.FACTURE in OperationsDevis.transitions(Statut.TRANSMIS))
    }

    @Test
    fun seul_un_devis_non_transmis_peut_etre_signe() {
        assertTrue(OperationsDevis.Action.SIGNER in OperationsDevis.transitions(Statut.ENVOYE))
        // La signature sur place reste possible sur un brouillon.
        assertTrue(OperationsDevis.Action.SIGNER in OperationsDevis.transitions(Statut.BROUILLON))
        assertFalse(OperationsDevis.Action.SIGNER in OperationsDevis.transitions(Statut.ACCEPTE))
        assertFalse(OperationsDevis.Action.SIGNER in OperationsDevis.transitions(Statut.FACTURE))
    }

    @Test
    fun un_brouillon_se_supprime_et_ne_se_transmet_pas() {
        assertTrue(OperationsDevis.Action.SUPPRIMER in OperationsDevis.transitions(Statut.BROUILLON))
        assertFalse(OperationsDevis.Action.TRANSMETTRE in OperationsDevis.transitions(Statut.BROUILLON))
    }
}
