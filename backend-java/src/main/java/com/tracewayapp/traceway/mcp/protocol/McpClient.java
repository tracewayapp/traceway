package com.tracewayapp.traceway.mcp.protocol;

/**
 * Who sent a request to an MCP server.
 *
 * @param token       which the tools call the API with. It is the one of this request rather than of the one that opened the
 *                    session: clients renew it in between
 * @param instanceUrl where the client reached this server
 */
public record McpClient(int userId, String token, String instanceUrl) {}
