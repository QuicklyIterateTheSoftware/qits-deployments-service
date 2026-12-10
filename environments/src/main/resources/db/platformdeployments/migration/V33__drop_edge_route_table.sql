-- THE EDGE ROUTE TABLES ARE GONE (qits-3261).
--
-- V23 kept one route table per edge, which the private edge read at its start. The edges are
-- retired, nothing reads a table, and GET /deployments/api/edge-routes/{edge} is removed. The host
-- rule reads the services' labels directly and needs no stored table.
--
-- A rollback to an earlier deployer still starts: its schema is not validated, and its table
-- rebuild only logs a warning when the table is missing.
drop table if exists pd_edge_route_table;
