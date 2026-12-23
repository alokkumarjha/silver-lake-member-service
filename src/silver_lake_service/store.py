from __future__ import annotations

import os
from datetime import datetime, timezone

from sqlalchemy import Boolean, DateTime, Integer, String, Text, UniqueConstraint, create_engine, func, select
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, sessionmaker


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


class Base(DeclarativeBase):
    pass


class SourceEvent(Base):
    __tablename__ = "source_events"
    __table_args__ = (
        UniqueConstraint("tenant_id", "source", "source_record_id", "event_time", name="uq_source_event"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    tenant_id: Mapped[str] = mapped_column(String(100), index=True)
    source: Mapped[str] = mapped_column(String(100))
    source_record_id: Mapped[str] = mapped_column(String(200))
    event_time: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    member_key: Mapped[str] = mapped_column(String(200), index=True)
    payload: Mapped[str] = mapped_column(Text)
    received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class GoldenMember(Base):
    __tablename__ = "golden_members"
    __table_args__ = (UniqueConstraint("tenant_id", "member_key", name="uq_tenant_member"),)

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    tenant_id: Mapped[str] = mapped_column(String(100), index=True)
    member_key: Mapped[str] = mapped_column(String(200), index=True)
    event_time: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    payload: Mapped[str] = mapped_column(Text)
    search_text: Mapped[str] = mapped_column(Text, default="")
    care_manager_id: Mapped[str | None] = mapped_column(String(200), index=True, nullable=True)
    open_gap_count: Mapped[int] = mapped_column(Integer, default=0)
    risk_tier: Mapped[str] = mapped_column(String(32), default="low")
    last_contact_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    preferred_language: Mapped[str | None] = mapped_column(String(32), nullable=True)
    appointment_within_14_days: Mapped[bool] = mapped_column(Boolean, default=False)
    do_not_contact: Mapped[bool] = mapped_column(Boolean, default=False)
    enrollment_status: Mapped[str | None] = mapped_column(String(64), nullable=True)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, onupdate=utcnow)


class Outcome(Base):
    __tablename__ = "outcomes"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    tenant_id: Mapped[str] = mapped_column(String(100), index=True)
    member_key: Mapped[str] = mapped_column(String(200), index=True)
    care_manager_id: Mapped[str] = mapped_column(String(200))
    outcome: Mapped[str] = mapped_column(String(100))
    occurred_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    details: Mapped[str] = mapped_column(Text, default="{}")


class IngestRun(Base):
    __tablename__ = "ingest_runs"

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    tenant_id: Mapped[str] = mapped_column(String(100), index=True)
    source: Mapped[str] = mapped_column(String(100))
    accepted: Mapped[int] = mapped_column(Integer, default=0)
    duplicates: Mapped[int] = mapped_column(Integer, default=0)
    rejected: Mapped[int] = mapped_column(Integer, default=0)
    completed_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class ClaimEvent(Base):
    __tablename__ = "claim_events"
    __table_args__ = (
        UniqueConstraint("tenant_id", "source", "claim_id", name="uq_claim_event"),
    )

    id: Mapped[int] = mapped_column(Integer, primary_key=True)
    tenant_id: Mapped[str] = mapped_column(String(100), index=True)
    source: Mapped[str] = mapped_column(String(100))
    claim_id: Mapped[str] = mapped_column(String(200))
    member_key: Mapped[str | None] = mapped_column(String(200), index=True, nullable=True)
    payload: Mapped[str] = mapped_column(Text)
    received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


def make_engine(url: str | None = None):
    database_url = url or os.getenv("DATABASE_URL", "sqlite:///./silver_lake.db")
    if database_url.startswith("postgres://"):
        database_url = database_url.replace("postgres://", "postgresql+psycopg://", 1)
    elif database_url.startswith("postgresql://") and "+psycopg" not in database_url:
        database_url = database_url.replace("postgresql://", "postgresql+psycopg://", 1)
    kwargs = {"check_same_thread": False} if database_url.startswith("sqlite") else {}
    return create_engine(database_url, pool_pre_ping=True, connect_args=kwargs)


engine = make_engine()
SessionLocal = sessionmaker(bind=engine, expire_on_commit=False)


def initialize() -> None:
    Base.metadata.create_all(engine)


def status_snapshot(session, tenant_id: str) -> dict:
    member_count = session.scalar(select(func.count()).select_from(GoldenMember).where(GoldenMember.tenant_id == tenant_id)) or 0
    outcome_count = session.scalar(select(func.count()).select_from(Outcome).where(Outcome.tenant_id == tenant_id)) or 0
    claim_count = session.scalar(select(func.count()).select_from(ClaimEvent).where(ClaimEvent.tenant_id == tenant_id)) or 0
    run = session.scalar(select(IngestRun).where(IngestRun.tenant_id == tenant_id).order_by(IngestRun.completed_at.desc()).limit(1))
    return {
        "members": member_count,
        "outcomes": outcome_count,
        "claims": claim_count,
        "last_run_at": run.completed_at.isoformat() if run else None,
        "last_run_source": run.source if run else None,
        "last_run_accepted": run.accepted if run else 0,
        "last_run_duplicates": run.duplicates if run else 0,
        "last_run_rejected": run.rejected if run else 0,
    }

