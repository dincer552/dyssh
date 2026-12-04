import io
import unittest
import zipfile
from unittest.mock import patch

import github_app


class GitHubAppSafetyTests(unittest.TestCase):
    def test_extracts_plain_text_actions_logs(self):
        archive = b"\xef\xbb\xbfBuild completed successfully"
        self.assertEqual(
            github_app._extract_action_logs(archive),
            "Build completed successfully",
        )

    def test_extracts_actions_logs_from_zip(self):
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as bundle:
            bundle.writestr("job.txt", "Build completed successfully")
        self.assertEqual(
            github_app._extract_action_logs(archive.getvalue()),
            "Build completed successfully",
        )

    def test_rejects_secret_paths_and_workflow_writes(self):
        for path in (
            "../outside.txt",
            ".env",
            "config/private_key",
            "app/release-signing.jks",
        ):
            with self.subTest(path=path), self.assertRaises(github_app.GitHubAppError):
                github_app._safe_repo_path(path)

        with self.assertRaises(github_app.GitHubAppError):
            github_app._safe_repo_path(".github/workflows/build.yml", write=True)

        self.assertEqual(
            github_app._safe_repo_path(".github/workflows/build.yml"),
            ".github/workflows/build.yml",
        )

    def test_installation_token_is_short_lived_and_scoped_to_one_repo(self):
        config = {
            "GITHUB_APP_ID": "6019198",
            "GITHUB_APP_INSTALLATION_ID": "188108575",
            "GITHUB_APP_OWNER": "dincer552",
        }
        with patch.object(
            github_app, "_credentials", return_value=("6019198", "188108575", "dincer552")
        ), patch.object(github_app, "_app_jwt", return_value="app-jwt"), patch.object(
            github_app,
            "_json_request",
            side_effect=[
                {"account": {"login": "dincer552"}},
                {"token": "installation-token"},
            ],
        ) as request:
            token = github_app._installation_token(
                config,
                repository="dyssh",
                permissions={"contents": "write", "metadata": "read"},
            )

        self.assertEqual(token, "installation-token")
        token_request = request.call_args_list[1]
        self.assertEqual(token_request.args[0], "/app/installations/188108575/access_tokens")
        self.assertEqual(token_request.kwargs["body"]["repositories"], ["dyssh"])
        self.assertEqual(
            token_request.kwargs["body"]["permissions"],
            {"contents": "write", "metadata": "read"},
        )
        self.assertIn("expires_at", token_request.kwargs["body"])

    def test_commit_targets_task_branch_not_default_branch(self):
        task_id = "12345678-1234-1234-1234-123456789abc"
        responses = [
            {"default_branch": "main"},
            github_app.GitHubAppError("not found", 404),
            {"object": {"sha": "base-sha"}},
            {"tree": {"sha": "base-tree"}},
            {"sha": "blob-sha"},
            {"sha": "new-tree"},
            {"sha": "commit-sha"},
            {},
        ]
        with patch.object(github_app, "_repo_token", return_value=("scoped-token", "dincer552/dyssh")), \
             patch.object(github_app, "_json_request", side_effect=responses) as request:
            result = github_app.commit_files(
                {"GITHUB_APP_ID": "6019198"},
                "dincer552",
                "dyssh",
                task_id,
                "Fix chat task handling",
                [{"path": "src/Feature.kt", "content": "class Feature"}],
            )

        self.assertEqual(result["base_branch"], "main")
        self.assertEqual(result["branch"], "dyssh-ai/" + task_id)
        self.assertEqual(result["commit"], "commit-sha")
        create_ref = request.call_args_list[-1]
        self.assertEqual(create_ref.kwargs["body"]["ref"], "refs/heads/dyssh-ai/" + task_id)
        self.assertEqual(create_ref.kwargs["body"]["sha"], "commit-sha")

    def test_commit_rejects_workflow_edits_before_network_access(self):
        with patch.object(github_app, "_repo_token") as repo_token:
            with self.assertRaises(github_app.GitHubAppError):
                github_app.commit_files(
                    {},
                    "dincer552",
                    "dyssh",
                    "12345678-1234-1234-1234-123456789abc",
                    "Change workflow",
                    [{"path": ".github/workflows/build.yml", "content": "workflow"}],
                )
        repo_token.assert_not_called()


if __name__ == "__main__":
    unittest.main()
