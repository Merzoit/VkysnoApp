from apps.core.models import AuditLog


def record_action(actor, action, entity_type, target, *, device=None, payload=None):
    AuditLog.objects.create(
        actor_user=actor,
        action=action,
        entity_type=entity_type,
        entity_id=str(target.pk),
        device=device,
        payload=payload or {},
    )
