# The course's KUMA template (course-demo/Dockerfile), adapted for Find Anything: Java 25, a UTF-8
# locale, the test corpus as the user's files, and the index built when the image is built.
# Stage the jar and the corpus first with `./gradlew kumaFiles` (see README.md).
FROM eclipse-temurin:25-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends python3-venv \
    && rm -rf /var/lib/apt/lists/*
RUN python3 -m venv /opt/runner
ENV PATH="/opt/runner/bin:${PATH}"
WORKDIR /lesson
RUN python -m pip install --no-cache-dir "kuma-defuzex[otlp]==0.3.10"
COPY evaluate.py preflight.py java_session.py local_model.py ./

# Java reads file names in the locale's encoding; without UTF-8, non-ASCII names can't be read.
# The base image already sets LC_ALL=en_US.UTF-8 (the only UTF-8 locale it has besides C.UTF-8);
# it is set again here so the image doesn't depend on that.
# FINDANY_HOME (the index, settings and conversations) is outside /workspace, whose files KUMA
# tracks, so the app's own bookkeeping doesn't show up as changes the agent made.
ENV LC_ALL=en_US.UTF-8 FINDANY_HOME=/var/lib/findany
COPY my-agent.jar /workspace/
COPY corpus /data/corpus
# Index the corpus now, so the first question of a Case doesn't wait for indexing (each answer
# has 120 seconds). Every run starts from this same index and an empty conversation.
# - Image layers keep file times to the second only, so the times are set to a whole second
#   first; otherwise the index's stored times (milliseconds) differ from what a container sees,
#   and every file is indexed again at the start of each run. The fixed date (the day the corpus
#   was made) also makes every build alike.
# - Lucene leaves write.lock behind. Copied up from this layer when a container writes to the
#   index, it would get a new creation time, which Lucene takes for another process tampering
#   with its lock; without it, the container creates its own.
# - The data folder is writable by any user, so the container can run as the host's user
#   (docker run --user), and the files it writes to the mounted results folder are the user's.
RUN find /data/corpus -exec touch -d "2026-10-23 12:00:00" {} + \
    && java -jar /workspace/my-agent.jar folders add /data/corpus \
    && rm /var/lib/findany/index/write.lock \
    && chmod -R a+rwX /var/lib/findany
# The agent profile, and the tool capability document it links (both read by KUMA's runner).
COPY requirement.md agent-capabilities.json /workspace/

ENV OTEL_TRACES_EXPORTER=otlp OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none
ENV PYTHONUNBUFFERED=1
CMD ["python", "evaluate.py"]
