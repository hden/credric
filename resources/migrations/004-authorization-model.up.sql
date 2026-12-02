ALTER TABLE data_model RENAME TO authorization_model;
--;;

ALTER TABLE data_model_property RENAME TO authorization_model_property;
--;;

ALTER TABLE data_model_activation RENAME TO authorization_model_activation;
--;;

ALTER TABLE data_model_tombstone RENAME TO authorization_model_tombstone;
--;;

ALTER TABLE authorization_model_property RENAME COLUMN data_model_id TO authorization_model_id;
--;;

ALTER TABLE authorization_model_activation RENAME COLUMN data_model_id TO authorization_model_id;
--;;

ALTER TABLE authorization_model_activation RENAME COLUMN data_model_property_id TO authorization_model_property_id;
--;;

ALTER TABLE authorization_model_tombstone RENAME COLUMN data_model_id TO authorization_model_id;
--;;

ALTER TABLE relationship RENAME COLUMN data_model_id TO authorization_model_id;
