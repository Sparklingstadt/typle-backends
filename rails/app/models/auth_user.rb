# A user of Better Auth (typle_auth_users, migration 0042 of typle-r): its id is the account ID, the owner_id of the
# account's data. The table belongs to typle-r. The rows are read and written as Better Auth's internal adapter reads and
# writes them (server/internal/store/auth.go), as Typle::CookieCache::UserRow.
class AuthUser < ApplicationRecord
  self.table_name = "typle_auth_users"

  COLUMNS = %w[id name email email_verified image created_at updated_at].freeze

  # The user with this id, or nil.
  def self.find_row(id)
    values = where(id: id).pick(*COLUMNS)
    values && row(values)
  end

  # createUser of the internal adapter: the row user, made now (its created_at and updated_at are not read), as it is
  # stored.
  def self.create_row(user)
    created = date_now
    user = user.dup.tap { |made| made.created_at = made.updated_at = created }
    user.email_verified = user.email_verified ? true : false
    insert_all([user.to_h.slice(*COLUMNS.map(&:to_sym))], record_timestamps: false, returning: false)
    user
  end

  # A row of the values of COLUMNS, in their order.
  def self.row(values)
    fields = COLUMNS.zip(values).to_h
    %w[created_at updated_at].each { |column| fields[column] = time(fields[column]) }
    Typle::CookieCache::UserRow.new(**fields.transform_keys(&:to_sym))
  end

  # A date as JavaScript's new Date() has it: now, to the millisecond, so that it reads back as it was cached (dateNow).
  def self.date_now = to_millisecond(Time.now)

  def self.to_millisecond(time) = Time.at(Rational(Typle::CookieCache.millis(time), 1000), in: "UTC")

  # A date read from the database as node-postgres reads it into a Date: to the millisecond, truncated.
  def self.time(value) = value && to_millisecond(value.to_time)
end
