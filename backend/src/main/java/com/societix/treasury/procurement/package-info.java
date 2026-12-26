/**
 * What other modules may read of procurement (SOC-115): the structured quotation rows of a purchase
 * request, for the copilot's tender comparison (SOC-183) and, later, capex resolutions (SOC-163). Every
 * call runs in a transaction under the society bound for row-level security; the caller checks that
 * the member may see the request.
 */
@org.springframework.modulith.NamedInterface("procurement")
package com.societix.treasury.procurement;
