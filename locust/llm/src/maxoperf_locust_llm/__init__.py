"""Load-test LLM streaming APIs from Locust."""

from ._client import LLMClient, LLMError
from ._parser import LLMResult

__version__ = "0.1.0"
__all__ = ["LLMClient", "LLMError", "LLMResult"]
