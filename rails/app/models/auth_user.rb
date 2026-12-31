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
  # stored. A user of that id already there breaks the unique key (ActiveRecord::RecordNotUnique), as Better Auth's
  # insert does.
  def self.create_row(user)
    created = date_now
    user = user.dup.tap { |made| made.created_at = made.updated_at = created }
    user.email_verified = user.email_verified ? true : false
    insert_all!([user.to_h.slice(*COLUMNS.map(&:to_sym))], record_timestamps: false, returning: false)
    user
  end

  # Whether a user has this address, compared in lower case (findUserByEmail).
  def self.email_taken?(email) = where(email: email.downcase).exists?

  # findUserByEmail with the user's password: [user, hash], the hash nil when the account has none; nil for an address of no
  # user (server/internal/store/email.go).
  def self.find_with_password(email)
    values = where(email: email).joins(AuthAccount::PASSWORD_JOIN).pick(*COLUMNS.map { |column| "typle_auth_users.#{column}" }, "credentials.password")
    values && [row(values.first(COLUMNS.size)), values.last]
  end

  # Deletes the account of the email login whose address was never confirmed: a new sign-up replaces it, and with it its
  # password and the link sent for it.
  def self.delete_unconfirmed(email)
    where(email: email, email_verified: false).where("starts_with(id, ?)", Typle::EmailLogin::PREFIX).delete_all
    nil
  end

  # Marks the user's address as confirmed; false when there is no such user (any more).
  def self.confirm(id) = where(id: id).update_all(email_verified: true, updated_at: date_now).positive?

  # The updateUser of a sign-in that copies the provider's name and image onto the user (overrideUserInfoOnSignIn),
  # through typle-r's user-update hook: the address (and whether it is confirmed) never changes, a blank name leaves the
  # name as it is, and a nil image (none given) leaves the image. updated_at is now.
  def self.update_profile(id, name, image)
    changes = { updated_at: date_now }
    changes[:name] = name unless Typle::Js.trim(name.to_s).empty?
    changes[:image] = image unless image.nil?
    where(id: id).update_all(changes)
    nil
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
