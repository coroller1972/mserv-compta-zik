-- Trimestre à partir duquel un musicien fait partie d'un groupe.
-- Null : membre depuis le début de l'année (il paie la cotisation au premier trimestre).
-- Un membre arrivé en cours d'année n'est facturé qu'à partir de son trimestre d'entrée
-- et ne paie pas la cotisation annuelle.
ALTER TABLE band_member
    ADD COLUMN joined_term_id UUID;

ALTER TABLE band_member
    ADD CONSTRAINT fk_band_member_joined_term
        FOREIGN KEY (joined_term_id)
        REFERENCES term (id)
        ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_band_member_joined_term ON band_member (joined_term_id);
