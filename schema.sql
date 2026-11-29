CREATE DATABASE IF NOT EXISTS uni_rooms CHARACTER SET utf8mb4;
USE uni_rooms;

CREATE TABLE users (
  id        INT AUTO_INCREMENT PRIMARY KEY,
  username  VARCHAR(30)  NOT NULL UNIQUE,
  pass_hash VARCHAR(120) NOT NULL,
  role      ENUM('user','admin') NOT NULL DEFAULT 'user'
);

CREATE TABLE rooms (
  id       INT AUTO_INCREMENT PRIMARY KEY,
  name     VARCHAR(50) NOT NULL UNIQUE,
  capacity INT NOT NULL
);

CREATE TABLE class_groups (
  id   INT AUTO_INCREMENT PRIMARY KEY,
  name VARCHAR(60) NOT NULL UNIQUE
);

CREATE TABLE teachers (
  id        INT AUTO_INCREMENT PRIMARY KEY,
  full_name VARCHAR(100) NOT NULL UNIQUE
);

CREATE TABLE bookings (
  id           INT AUTO_INCREMENT PRIMARY KEY,
  room_id      INT NOT NULL,
  user_id      INT NOT NULL,
  teacher_id   INT NOT NULL,
  class_group  VARCHAR(60) NOT NULL,
  subject_name VARCHAR(100) NOT NULL,
  start_ts     DATETIME NOT NULL,
  end_ts       DATETIME NOT NULL,
  FOREIGN KEY (room_id) REFERENCES rooms(id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
  FOREIGN KEY (teacher_id) REFERENCES teachers(id) ON DELETE RESTRICT,
  INDEX (room_id, start_ts),
  INDEX (class_group, start_ts),
  INDEX (teacher_id, start_ts)
);

INSERT INTO rooms(name, capacity) VALUES ('A101', 30), ('A102', 60), ('Lab B2', 20);
INSERT INTO class_groups(name) VALUES ('INF-1A'), ('INF-2A'), ('MAT-1B');
INSERT INTO teachers(full_name) VALUES ('Jan Kowalski'), ('Anna Nowak'), ('Piotr Zielinski');