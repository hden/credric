ALTER TABLE write_transaction RENAME TO "transaction";
--;;

ALTER TABLE relationship RENAME COLUMN target_type TO target_type_id;
--;;

ALTER TABLE relationship RENAME COLUMN relation_name TO relation_id;
--;;

ALTER TABLE relationship RENAME COLUMN subject_type TO subject_type_id;
--;;

ALTER TABLE relationship RENAME COLUMN subject_relation_name TO subject_relation_id;
--;;

ALTER TABLE metadata RENAME COLUMN name TO key_id;
