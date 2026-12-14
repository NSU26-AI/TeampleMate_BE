CREATE INDEX room_members_user_status_room_idx ON room_members(user_id, status, room_id);
CREATE INDEX rooms_created_id_idx ON rooms(created_at DESC, id DESC);
