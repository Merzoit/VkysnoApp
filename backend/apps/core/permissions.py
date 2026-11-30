from __future__ import annotations

from rest_framework.permissions import BasePermission

from apps.accounts.models import RoleCode


class HasRole(BasePermission):
    allowed_roles: tuple[str, ...] = ()

    def has_permission(self, request, view) -> bool:
        user = request.user
        if not user or not user.is_authenticated:
            return False
        if user.is_superuser:
            return True
        role = getattr(user, "role", None)
        if role is None:
            return False
        return role.code in self.allowed_roles


class IsAdminRole(HasRole):
    allowed_roles = (RoleCode.ADMIN,)


class IsOperatorRole(HasRole):
    allowed_roles = (RoleCode.ADMIN, RoleCode.OPERATOR)


class IsKitchenRole(HasRole):
    allowed_roles = (RoleCode.ADMIN, RoleCode.KITCHEN)
