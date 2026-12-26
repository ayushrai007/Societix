/**
 * Raising a helpdesk ticket from another module, such as a ticket draft the member confirmed in the
 * copilot (SOC-181, AI-03). The ticket is raised in the caller's transaction, as the member.
 */
@org.springframework.modulith.NamedInterface("ticket-raising")
package com.societix.helpdesk.raising;
