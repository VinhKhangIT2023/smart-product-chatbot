-- Establish the Flyway-managed web schema without prematurely creating feature tables.
-- The durable baseline record is Flyway's schema history; accounts/catalog come in W04/W03.
-- Apply UTC only to this migration connection, never to the shared server globally.
SET SESSION time_zone = '+00:00';
