from django.contrib.auth.forms import AuthenticationForm
from django.core.exceptions import ValidationError

from . import login_throttle
from .access import user_is_panel_admin


class PanelAuthenticationForm(AuthenticationForm):
    def clean(self):
        ip = self.request.META.get("REMOTE_ADDR", "")
        username = self.cleaned_data.get("username", "")
        if login_throttle.is_blocked(username, ip):
            raise ValidationError("Слишком много попыток. Попробуйте через 15 минут.")
        try:
            data = super().clean()
        except ValidationError:
            login_throttle.register_failure(username, ip)
            raise
        login_throttle.clear_failures(username, ip)
        return data

    def confirm_login_allowed(self, user):
        if not user_is_panel_admin(user):
            raise self.get_invalid_login_error()
