package io.github.q7nm.spark.app.profile;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;

public interface ProfileApi {
    ProfileDetails get();

    ProfileDetails updateText(String description, String status, ProfileDetails.Visibility visibility)
            throws SQLException, IOException, GeneralSecurityException;

    ProfileDetails importAvatar(Path path) throws SQLException, IOException, GeneralSecurityException;

    ProfileDetails clearAvatar() throws SQLException, IOException, GeneralSecurityException;
}
