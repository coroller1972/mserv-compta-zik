-- Trimestre à partir duquel un musicien ne fait plus partie d'un groupe.
-- Null : membre actuel. Un ancien membre reste rattaché au groupe pour les trimestres précédant sa sortie,
-- afin que sa cotisation déjà facturée continue de compter dans ces trimestres.
ALTER TABLE band_member
    ADD COLUMN left_term_id UUID;

ALTER TABLE band_member
    ADD CONSTRAINT fk_band_member_left_term
        FOREIGN KEY (left_term_id)
        REFERENCES term (id)
        ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_band_member_left_term ON band_member (left_term_id);
