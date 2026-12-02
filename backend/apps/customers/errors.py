from rest_framework.exceptions import APIException


class CustomerError(APIException):
    def __init__(self, code, message, status=409):
        self.status_code = status
        self.default_code = code
        super().__init__(detail=message)
