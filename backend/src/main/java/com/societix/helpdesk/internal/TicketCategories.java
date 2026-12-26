package com.societix.helpdesk.internal;

import com.societix.helpdesk.data.TicketRepository;
import com.societix.helpdesk.domain.Category;
import com.societix.helpdesk.domain.HelpdeskException;
import com.societix.platform.identity.domain.TenantSql;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The ticket categories a society owns (SOC-221, HD-02): rows, not a fixed list, one level of
 * subcategories deep. A society with no category yet gets six defaults the first time they are read
 * or a ticket is raised. A category is never deleted, only made inactive.
 */
@Service
public class TicketCategories {

    private static final String NOT_FOUND = "Ticket category was not found";
    private static final String DUPLICATE = "A category with this name already exists at this level";

    private final TenantSql tenantSql;
    private final TicketRepository tickets;

    public TicketCategories(TenantSql tenantSql, TicketRepository tickets) {
        this.tenantSql = tenantSql;
        this.tickets = tickets;
    }

    @Transactional
    public List<Category> all(UUID societyId) {
        tenantSql.setTenant(societyId);
        tickets.seedDefaultCategories(societyId);
        return tickets.categories();
    }

    @Transactional(readOnly = true)
    public Category one(UUID societyId, UUID categoryId) {
        tenantSql.setTenant(societyId);
        return find(categoryId);
    }

    /** Adds a category, or a subcategory when {@code parentId} names a top-level category. */
    @Transactional
    public Category create(UUID societyId, String name, UUID parentId) {
        tenantSql.setTenant(societyId);
        tickets.seedDefaultCategories(societyId);
        if (parentId != null && find(parentId).parentId() != null) {
            throw HelpdeskException.invalid("A subcategory cannot have subcategories of its own");
        }
        UUID id = UUID.randomUUID();
        if (!tickets.insertCategory(societyId, id, parentId, name.trim())) {
            throw HelpdeskException.conflict(DUPLICATE);
        }
        return find(id);
    }

    /** Renames a category or turns it on or off. A null field keeps its value. */
    @Transactional
    public Category change(UUID societyId, UUID categoryId, String name, Boolean active) {
        tenantSql.setTenant(societyId);
        Category current = find(categoryId);
        try {
            if (!tickets.updateCategory(categoryId, current.parentId(), name == null ? current.name() : name.trim(),
                    active == null ? current.active() : active)) {
                throw HelpdeskException.conflict(DUPLICATE);
            }
        } catch (DuplicateKeyException _) {
            throw HelpdeskException.conflict(DUPLICATE);
        }
        return find(categoryId);
    }

    /**
     * The category of a new ticket, in the caller's transaction: by id, or by top-level name with
     * a fallback to the legacy code. It must be an active top-level category.
     */
    Category forNewTicket(UUID societyId, UUID categoryId, String categoryName) {
        tickets.seedDefaultCategories(societyId);
        Category category = categoryId != null
                ? tickets.category(categoryId).orElse(null)
                : findByNameOrLegacyCode(categoryName);
        if (category == null || !category.active() || category.parentId() != null) {
            throw HelpdeskException.invalid("The category must be an active top-level category of this society");
        }
        return category;
    }

    /** The subcategory of a new ticket, or null when none was given. It must be active and sit under {@code category}. */
    Category subcategoryOf(Category category, UUID subcategoryId) {
        if (subcategoryId == null) {
            return null;
        }
        Category subcategory = tickets.category(subcategoryId).orElse(null);
        if (subcategory == null || !subcategory.active() || !category.id().equals(subcategory.parentId())) {
            throw HelpdeskException.invalid("subcategoryId must be an active subcategory of the category");
        }
        return subcategory;
    }

    private Category findByNameOrLegacyCode(String name) {
        if (name == null) {
            return null;
        }
        return tickets.categories().stream()
                .filter(category -> category.parentId() == null && category.name().equalsIgnoreCase(name))
                .findFirst()
                .or(() -> tickets.categoryByLegacyCode(name.toUpperCase(Locale.ROOT)))
                .orElse(null);
    }

    private Category find(UUID categoryId) {
        return tickets.category(categoryId).orElseThrow(() -> HelpdeskException.notFound(NOT_FOUND));
    }
}
