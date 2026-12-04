ALTER TABLE material_block DROP CHECK material_block_chk_1;
ALTER TABLE material_block ADD CONSTRAINT material_block_chk_1 CHECK (block_type IN ('TITLE', 'PARAGRAPH', 'LIST', 'IMAGE', 'TABLE'));
