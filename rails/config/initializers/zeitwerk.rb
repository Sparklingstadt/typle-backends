# The constants whose names Zeitwerk would not guess from their files.
Rails.autoloaders.each do |autoloader|
  autoloader.inflector.inflect("oauth_state" => "OAuthState", "oauth_callback" => "OAuthCallback")
end
