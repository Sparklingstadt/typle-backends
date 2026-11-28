require "securerandom"

module Typle
  # generateId of @better-auth/core/utils/id: the ids and tokens of Better Auth's rows (users of a login, sessions,
  # accounts, verifications) are letters and digits drawn from the system's random source, as
  # createRandomStringGenerator("a-z", "A-Z", "0-9") draws them (GenerateID of server/internal/store/auth.go).
  module AuthId
    ALPHABET = [*"a".."z", *"A".."Z", *"0".."9"].freeze

    module_function

    # size letters and digits, 32 when size is not positive.
    def generate(size = 32)
      size = 32 unless size.positive?
      Array.new(size) { ALPHABET[SecureRandom.random_number(ALPHABET.size)] }.join
    end
  end
end
