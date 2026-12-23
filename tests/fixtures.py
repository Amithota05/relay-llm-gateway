import json
from pathlib import Path

MODEL = "gpt-4o-mini"
COMPLETION = dict(
    id="chatcmpl-fixture",
    object="chat.completion",
    model=MODEL,
    created=1730000000,
    choices=[
        dict(
            index=0,
            message=dict(role="assistant", content="Hello from the local mock."),
            finish_reason="stop",
        )
    ],
    usage=dict(prompt_tokens=30, completion_tokens=10, total_tokens=40),
)


def event(text="", finish=None):
    obj = dict(
        id="chatcmpl-fixture",
        object="chat.completion.chunk",
        model=MODEL,
        created=1730000000,
        choices=[
            dict(index=0, delta={"content": text} if text else {}, finish_reason=finish)
        ],
    )
    return "data: " + json.dumps(obj) + "\n\n"


def streaming():
    usage = dict(COMPLETION, object="chat.completion.chunk", choices=[])
    return (
        event("Hello from ")
        + event("the local mock.")
        + event(finish="stop")
        + "data: "
        + json.dumps(usage)
        + "\n\ndata: [DONE]\n\n"
    )


def mapping(stream=False, delay=0, body=None, status=200):
    response = dict(
        status=status,
        headers={"Content-Type": "text/event-stream" if stream else "application/json"},
        body=body
        if body is not None
        else streaming()
        if stream
        else json.dumps(COMPLETION),
    )
    if delay:
        response["fixedDelayMilliseconds"] = delay
    if status == 429:
        response["headers"]["Retry-After"] = "5"
    request = {"method": "POST", "urlPath": "/v1/chat/completions"}
    if stream:
        request["bodyPatterns"] = [{"matchesJsonPath": "$[?(@.stream == true)]"}]
    return dict(priority=1 if stream else 5, request=request, response=response)


if __name__ == "__main__":
    for name, stream in [("chat", False), ("stream", True)]:
        Path("ops/mocks/mappings/" + name + ".json").write_text(
            json.dumps(mapping(stream), indent=2)
        )
