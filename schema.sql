CREATE DATABASE IF NOT EXISTS uni_rooms
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;
USE uni_rooms;

DROP TABLE IF EXISTS campus_updates, bookings, subjects, teachers, class_groups, rooms, users;

-- ---------------------------------------------------------------- 1. users
CREATE TABLE users (
  id        INT UNSIGNED          NOT NULL AUTO_INCREMENT,
  username  VARCHAR(254)          NOT NULL,
  email     VARCHAR(254)          NULL,
  pass_hash VARCHAR(255)          NOT NULL,
  role      ENUM('student', 'teacher', 'admin') NOT NULL DEFAULT 'student',
  must_change_password BOOLEAN    NOT NULL DEFAULT FALSE,
  recruitment_application_id VARCHAR(64) NULL,
  CONSTRAINT pk_users          PRIMARY KEY (id),
  CONSTRAINT uq_users_username UNIQUE (username),
  CONSTRAINT uq_users_email UNIQUE (email),
  CONSTRAINT uq_users_recruitment_application UNIQUE (recruitment_application_id),
  CONSTRAINT ck_users_username CHECK (CHAR_LENGTH(TRIM(username)) >= 3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 2. rooms
CREATE TABLE rooms (
  id       INT UNSIGNED NOT NULL AUTO_INCREMENT,
  name     VARCHAR(50)  NOT NULL,
  capacity INT UNSIGNED NOT NULL,
  CONSTRAINT pk_rooms          PRIMARY KEY (id),
  CONSTRAINT uq_rooms_name     UNIQUE (name),
  CONSTRAINT ck_rooms_capacity CHECK (capacity BETWEEN 1 AND 1000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 3. class_groups
CREATE TABLE class_groups (
  id   INT UNSIGNED NOT NULL AUTO_INCREMENT,
  name VARCHAR(60)  NOT NULL,
  size INT UNSIGNED NOT NULL DEFAULT 0,
  CONSTRAINT pk_class_groups      PRIMARY KEY (id),
  CONSTRAINT uq_class_groups_name UNIQUE (name),
  CONSTRAINT ck_class_groups_name CHECK (CHAR_LENGTH(TRIM(name)) >= 2)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 4. teachers
CREATE TABLE teachers (
  id        INT UNSIGNED NOT NULL AUTO_INCREMENT,
  full_name VARCHAR(100) NOT NULL,
  CONSTRAINT pk_teachers           PRIMARY KEY (id),
  CONSTRAINT uq_teachers_full_name UNIQUE (full_name),
  CONSTRAINT ck_teachers_name      CHECK (CHAR_LENGTH(TRIM(full_name)) >= 3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 5. subjects
CREATE TABLE subjects (
  id   INT UNSIGNED NOT NULL AUTO_INCREMENT,
  name VARCHAR(100) NOT NULL,
  CONSTRAINT pk_subjects      PRIMARY KEY (id),
  CONSTRAINT uq_subjects_name UNIQUE (name),
  CONSTRAINT ck_subjects_name CHECK (CHAR_LENGTH(TRIM(name)) >= 2)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ---------------------------------------------------------------- 6. bookings
CREATE TABLE bookings (
  id             INT UNSIGNED NOT NULL AUTO_INCREMENT,
  room_id        INT UNSIGNED NOT NULL,
  user_id        INT UNSIGNED NOT NULL,
  teacher_id     INT UNSIGNED NOT NULL,
  class_group_id INT UNSIGNED NOT NULL,
  subject_id     INT UNSIGNED NOT NULL,
  start_ts       DATETIME     NOT NULL,
  end_ts         DATETIME     NOT NULL,
  series_id      CHAR(36)     NULL,
  CONSTRAINT pk_bookings             PRIMARY KEY (id),
  CONSTRAINT uq_bookings_room_start  UNIQUE (room_id, start_ts),
  CONSTRAINT fk_bookings_room        FOREIGN KEY (room_id) REFERENCES rooms (id)
                                     ON DELETE RESTRICT ON UPDATE CASCADE,
  CONSTRAINT fk_bookings_user        FOREIGN KEY (user_id) REFERENCES users (id)
                                     ON DELETE RESTRICT ON UPDATE CASCADE,
  CONSTRAINT fk_bookings_teacher     FOREIGN KEY (teacher_id) REFERENCES teachers (id)
                                     ON DELETE RESTRICT ON UPDATE CASCADE,
  CONSTRAINT fk_bookings_class_group FOREIGN KEY (class_group_id) REFERENCES class_groups (id)
                                     ON DELETE RESTRICT ON UPDATE CASCADE,
  CONSTRAINT fk_bookings_subject     FOREIGN KEY (subject_id) REFERENCES subjects (id)
                                     ON DELETE RESTRICT ON UPDATE CASCADE,
  CONSTRAINT ck_bookings_time        CHECK (end_ts > start_ts),
  KEY ix_bookings_start_ts (start_ts),
  KEY ix_bookings_room_time (room_id, start_ts, end_ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE event_outbox (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  event_id      CHAR(36)        NOT NULL,
  aggregate_key VARCHAR(100)    NOT NULL,
  event_type    VARCHAR(100)    NOT NULL,
  payload       JSON            NOT NULL,
  created_at    TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
  published_at  TIMESTAMP       NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uq_event_outbox_id (event_id),
  KEY ix_event_outbox_pending (published_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE campus_updates (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  kind       ENUM('notice', 'event') NOT NULL,
  title      VARCHAR(150) NOT NULL,
  body       VARCHAR(2000) NOT NULL,
  event_at   DATETIME NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY ix_campus_updates_event_at (kind, event_at, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- =====================================================================================
--  DANE PRZYKŁADOWE
-- =====================================================================================
INSERT INTO users (id, username, pass_hash, role) VALUES
  (1, 'jan.kowalski',     'ixA5Eqx+1PDwBziAM3cC7g==:X16LE+K/5LKuHgJt25qvudT0iWdhRrI/IypmSXAwTQY=', 'teacher'),
  (2, 'anna.nowak',       'Noy1KERqCzqix6QMDltz7g==:iMAnbjuVokywNfdRKSNcyg+BPmgXkFa/foQPcxCHW+Y=', 'teacher'),
  (3, 'piotr.zielinski',  'J7J0G+Ud3IiCJhapR2ymMw==:hCniR6yKzy2gI/BsgCQys5IevUNrcID7ODfzQXtfJBo=', 'student'),
  (4, 'maria.wisniewska', 'CI+nc623rGrbkBLP9BvT9A==:T6N7jY/07v6If3vYeyBasA9Kp4RAeUB+IUsYNeU1Lsw=', 'student'),
  (5, 'krzysztof.nowak',  'HweHKqvBPIkIMibKhXG8wQ==:ZptKWqgwNGtkTjUlS09wlXSXPJB4iAUysxFlp4e7bYw=', 'student');

INSERT INTO rooms (id, name, capacity) VALUES
  (1, '101', 60),
  (2, '102', 30),
  (3, 'A',   300),
  (4, '201', 24),
  (5, '202', 24),
  (6, '301', 80),
  (7, 'L1',  16),
  (8, 'L2',  16),
  (9, 'S1',  20);

INSERT INTO teachers (id, full_name) VALUES
  (1, 'Jan Kowalski'),
  (2, 'Anna Nowak'),
  (3, 'Piotr Zieliński'),
  (4, 'Maria Wiśniewska'),
  (5, 'Krzysztof Nowak');

INSERT INTO class_groups (id, name) VALUES
  (1, 'INF-1A'),
  (2, 'INF-1B'),
  (3, 'INF-2A'),
  (4, 'LAB-1'),
  (5, 'SEM-1');

INSERT INTO subjects (id, name) VALUES
  (1, 'Bazy danych'),
  (2, 'Algorytmy i struktury danych'),
  (3, 'Architektura komputerów'),
  (4, 'Programowanie obiektowe'),
  (5, 'Matematyka dyskretna'),
  (6, 'Fizyka laboratoryjna'),
  (7, 'Sieci komputerowe'),
  (8, 'Systemy operacyjne'),
  (9, 'Seminarium dyplomowe'),
  (10, 'Inżynieria oprogramowania'),
  (11, 'Chemia ogólna');

-- bloki 90-minutowe z 15-minutowymi przerwami
INSERT INTO bookings (room_id, user_id, teacher_id, class_group_id, subject_id, start_ts, end_ts) VALUES
  (1, 1, 1, 1, 1,  '2026-12-14 07:30:00', '2026-12-14 09:00:00'),
  (1, 2, 2, 2, 2,  '2026-12-14 09:15:00', '2026-12-14 10:45:00'),
  (3, 1, 1, 1, 3,  '2026-12-14 11:00:00', '2026-12-14 12:30:00'),
  (4, 3, 3, 3, 4,  '2026-12-14 09:15:00', '2026-12-14 10:45:00'),
  (4, 3, 3, 3, 4,  '2026-12-15 09:15:00', '2026-12-15 10:45:00'),
  (6, 2, 2, 2, 5,  '2026-12-15 11:00:00', '2026-12-15 12:30:00'),
  (7, 4, 4, 4, 6,  '2026-12-15 12:45:00', '2026-12-15 14:15:00'),
  (7, 4, 4, 4, 6,  '2026-12-16 12:45:00', '2026-12-16 14:15:00'),
  (2, 5, 5, 2, 7,  '2026-12-16 14:30:00', '2026-12-16 16:00:00'),
  (5, 5, 5, 3, 8,  '2026-12-16 16:15:00', '2026-12-16 17:45:00'),
  (1, 1, 1, 1, 1,  '2026-12-17 07:30:00', '2026-12-17 09:00:00'),
  (9, 2, 2, 5, 9,  '2026-12-17 18:00:00', '2026-12-17 19:30:00'),
  (6, 3, 3, 1, 10, '2026-12-18 19:45:00', '2026-12-18 21:15:00'),
  (3, 4, 4, 4, 11, '2026-12-18 09:15:00', '2026-12-18 10:45:00');